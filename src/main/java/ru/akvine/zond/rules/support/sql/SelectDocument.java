package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.SqlLexer;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.RelationalQueries.Kind;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/** Общая для всех проверок карта парных скобок, границ SELECT и видимых имён CTE. */
public final class SelectDocument {
    private static final Set<String> SET_OPERATORS = Set.of("union", "intersect", "except", "minus");
    private static final int MAX_BLOCKS = 256;
    private static final int MAX_TOKENS = 24_576;

    private final SqlTokens sql;
    private final String source;
    private final DbSchema schema;
    private final boolean nativeSql;
    private final boolean postgres;
    private final BiConsumer<Kind, String> findings;
    private final int[] pairs;
    private final Set<String> commonTables = new HashSet<>();
    private final Map<Integer, SelectBlock> blocks = new LinkedHashMap<>();

    private SelectDocument(String source, SqlTokens sql, DbSchema schema, boolean nativeSql,
                           boolean postgres, BiConsumer<Kind, String> findings) {
        this.source = source;
        this.sql = sql;
        this.schema = schema;
        this.nativeSql = nativeSql;
        this.postgres = postgres && nativeSql;
        this.findings = findings;
        this.pairs = new int[sql.size()];
    }

    public static void inspect(String text, DbSchema schema, boolean nativeSql,
                               boolean postgres, BiConsumer<Kind, String> findings) {
        SqlTokens sql = SqlTokens.parse(text);
        if (sql.size() > MAX_TOKENS || !sql.singleStatement()) {
            return;
        }
        SelectDocument query = new SelectDocument(text, sql, schema, nativeSql, postgres, findings);
        if (query.postgres) {
            PostgresWrites.inspect(sql, text, schema, findings);
        }
        if (!query.index()) {
            return;
        }
        if (query.postgres && sql.is(0, "with") && sql.is(1, "recursive")) {
            RecursiveSelect.inspect(query);
        }
        for (SelectBlock block : query.blocks.values()) {
            SelectFunctions functions = new SelectFunctions(block);
            functions.inspect();
            if (!nativeSql) {
                SelectJoins.inspectFilters(block);
            } else {
                SelectJoins.inspect(block, functions);
                new SelectSubqueries(block, functions).inspect();
                if (query.postgres) {
                    new PostgresGroups(block, functions).inspect();
                    PostgresRowLocks.inspect(block, functions);
                }
            }
        }
    }

    /** Для анализа объёма загрузки нужен только внешний блок без диагностик синтаксиса. */
    public static boolean smallResult(String text, DbSchema schema) {
        SqlTokens tokens = SqlTokens.parse(text);
        int start = tokens.command();
        if (tokens.size() > MAX_TOKENS || !tokens.singleStatement() || !tokens.is(start, "select")
                || tokens.find(start, 0, "where") < 0) {
            return false;
        }
        SelectDocument document = new SelectDocument(text, tokens, schema, true, false, (kind, message) -> {});
        SelectBlock outer = document.index() ? document.block(start) : null;
        return outer != null && new SelectionKeys(outer).small();
    }

    private boolean index() {
        int[] open = new int[129];
        List<Integer> starts = new ArrayList<>();
        boolean with = false;
        for (int i = 0; i < sql.size(); i++) {
            switch (sql.symbol(i)) {
                case "(" -> open[sql.depth(i)] = i;
                case ")" -> {
                    int first = open[sql.depth(i)];
                    pairs[i] = first + 1;
                    pairs[first] = i + 1;
                }
                case "with" -> with = true;
                case "select" -> {
                    if (starts.size() == MAX_BLOCKS) {
                        return false;
                    }
                    starts.add(i);
                }
                default -> {
                    // Предложения внутри SELECT будут обработаны после сопоставления скобок.
                }
            }
        }
        if (starts.isEmpty()) {
            return false;
        }
        if (with) {
            collectCtes();
        }
        for (int start : starts) {
            int end = end(start);
            if (end > start + 1) {
                blocks.put(start, new SelectBlock(this, start, end));
            }
        }
        return true;
    }

    private void collectCtes() {
        for (int i = 0; i < sql.size(); i++) {
            if (!sql.is(i, "as")) {
                continue;
            }
            int first = i + 1;
            if (sql.is(first, "not")) {
                first++;
            }
            if (sql.is(first, "materialized")) {
                first++;
            }
            int name = sql.is(i - 1, ")") ? pair(i - 1) - 1 : i - 1;
            if (sql.is(first, "(") && sql.identifier(name)
                    && (sql.is(name - 1, "with") || sql.is(name - 1, "recursive") || sql.is(name - 1, ","))) {
                commonTables.add(sql.name(name));
            }
        }
    }

    private int end(int start) {
        int depth = sql.depth(start);
        for (int i = start + 1; i < sql.size(); i++) {
            // Присваивания SELECT в пакетах T-SQL могут следовать друг за другом без точки с запятой.
            if (sql.depth(i) < depth || sql.is(i, ";") || sql.is(i, "select")
                    || SET_OPERATORS.contains(sql.symbol(i))) {
                return i;
            }
            if (sql.is(i, "(")) {
                i = pair(i);
            }
        }
        return sql.size();
    }

    public int pair(int index) {
        return sql.has(index) ? pairs[index] - 1 : -1;
    }

    public SelectBlock block(int start) {
        return blocks.get(start);
    }

    /** Строковый литерал и параметр JDBC после маскирования имеют одинаковый токен. */
    public boolean nonEmptyLiteral(int index) {
        if (!sql.is(index, "?")) {
            return false;
        }
        int start = sql.tokens().get(index).start();
        return source.charAt(start) == '\'' && SqlLexer.quotedEnd(source, start, '\'') > start + 2;
    }

    public boolean unvisitedProjection(int start) {
        for (SelectBlock parent : blocks.values()) {
            if (parent.start() >= start) {
                break;
            }
            if (parent.part("select").contains(start) && parent.part("group").empty()) {
                QuerySpan where = parent.part("where").unwrap(this);
                if (where.size() == 1 && where.starts(sql, "false")) {
                    return true;
                }
                if (where.size() == 3 && sql.is(where.start() + 1, "=")) {
                    String left = sql.symbol(where.start());
                    String right = sql.symbol(where.end() - 1);
                    if (left.matches("[0-9]{1,9}") && right.matches("[0-9]{1,9}")
                            && Integer.parseInt(left) != Integer.parseInt(right)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public SelectBlock nextOperand(SelectBlock current) {
        int begin = current.start();
        int end = current.end();
        while (sql.is(end, ")")) {
            int open = pair(end);
            if (open != begin - 1 || open > 0 && !sql.is(open - 1, "(")
                    && !SET_OPERATORS.contains(sql.symbol(open - 1)) && !sql.is(open - 1, "all")) {
                return null;
            }
            begin = open;
            end++;
        }
        if (!SET_OPERATORS.contains(sql.symbol(end))) {
            return null;
        }
        int start = end + 1;
        if (sql.is(start, "all") || sql.is(start, "distinct")) {
            start++;
        }
        while (sql.is(start, "(")) {
            start++;
        }
        return block(start);
    }

    public int skipSubquery(int index) {
        if (sql.is(index, "(") && (sql.is(index + 1, "select") || sql.is(index + 1, "with"))) {
            return pair(index);
        }
        return index;
    }

    public DbSchema.Table table(String table) {
        if (!nativeSql || commonTables.contains(table)) {
            return null;
        }
        return schema.findDeclaredTable(table).filter(t -> !t.isOpaque()).orElse(null);
    }

    public SqlTokens sql() {
        return sql;
    }

    public boolean postgres() {
        return postgres;
    }

    public void report(Kind kind, String detail) {
        findings.accept(kind, detail);
    }
}

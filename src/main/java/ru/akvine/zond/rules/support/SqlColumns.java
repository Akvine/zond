package ru.akvine.zond.rules.support;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Ссылки на колонки одного блока SQL. У JOIN проверяем только явно квалифицированные имена.
 * Составные запросы и неизвестные области видимости не подменяем таблицами из внешнего запроса.
 */
public final class SqlColumns {
    private static final Set<String> SOURCES = Set.of("from", "join", "using");
    private static final Set<String> BOUNDARIES = Set.of("where", "order", "group", "having", "limit",
            "offset", "fetch", "returning", "set", "on", "union", "except", "intersect", "window", "for");
    private static final Set<String> RESERVED = Set.of("select", "distinct", "all", "as", "and", "or", "not",
            "null", "true", "false", "is", "in", "between", "like", "ilike", "escape", "exists", "default",
            "case", "when", "then", "else", "end", "asc", "desc", "nulls", "first", "last", "by", "collate",
            "outer", "inner", "left", "right", "full", "cross", "natural", "lateral", "only", "rows", "row",
            "current_timestamp", "current_date", "current_time", "localtimestamp", "localtime", "current_user",
            "session_user", "system_user", "user", "current_schema", "current_catalog", "sysdate", "systimestamp",
            "rownum", "rowid", "ctid", "xmin", "xmax", "cmin", "cmax", "tableoid", "oid", "nextval", "currval");
    private static final Set<String> COMPARISONS = Set.of("=", "==", "<>", "!=", "<", ">", "<=", ">=",
            "like", "ilike", "in", "is", "between");
    private static final Set<String> SYSTEM_COLUMNS = Set.of(
            "ctid", "rowid", "rownum", "xmin", "xmax", "cmin", "cmax", "tableoid");
    private static final Set<String> SET_OPERATORS = Set.of("union", "except", "intersect");
    private final SqlTokens sql;
    private final Map<String, String> aliases = new HashMap<>();
    private final Set<String> outputNames = new HashSet<>();
    private final Map<String, Set<String>> columns = new LinkedHashMap<>();
    private final Set<Integer> declarations = new HashSet<>();
    private int sources;
    private String primary;

    public SqlColumns(SqlTokens sql) {
        this.sql = sql;
    }

    /** Только доказанные связи псевдонимов с таблицами одного внешнего SELECT. */
    public static Map<String, String> projectionSources(SqlTokens sql) {
        SqlColumns block = new SqlColumns(sql);
        if (!sql.is(0, "select") || !block.collectSources()) {
            return Map.of();
        }
        return Map.copyOf(block.aliases);
    }

    public Map<String, Set<String>> references() {
        if (!sql.singleStatement()) {
            return Map.of();
        }
        if (sql.is(0, "insert")) {
            return insertColumns();
        }
        if (!(sql.is(0, "select") || sql.is(0, "update") || sql.is(0, "delete")) || !collectSources()) {
            return Map.of();
        }
        collectNames();
        return columns;
    }

    public Map<String, Set<String>> insertColumns() {
        if (!sql.is(1, "into") || !sql.identifier(2)) {
            return Map.of();
        }
        int table = sql.qualifiedNameEnd(2);
        columns.put(sql.name(table), new LinkedHashSet<>());
        int open = table + 1;
        int close = sql.close(open);
        if (close < 0) {
            return columns;
        }
        for (int i = open + 1; i < close; i += 2) {
            if (!sql.identifier(i) || i + 1 < close && !sql.is(i + 1, ",")) {
                return Map.of();
            }
            add(sql.name(table), sql.name(i));
        }
        return columns;
    }

    public boolean collectSources() {
        boolean fromList = false;
        for (int i = 0; i < sql.size(); i++) {
            String symbol = sql.symbol(i);
            if ((i > 0 && "select".equals(symbol)) || SET_OPERATORS.contains(symbol)) {
                return false;
            }
            if (sql.depth(i) != 0) {
                continue;
            }
            // Псевдоним в SELECT id display_id FROM ... ORDER BY display_id.
            if (sources == 0 && sql.is(0, "select") && usable(i) && (usable(i - 1) || sql.is(i - 1, ")"))
                    && (sql.is(i + 1, "from") || sql.is(i + 1, ","))) {
                outputNames.add(sql.name(i));
                declarations.add(i);
            }
            if (BOUNDARIES.contains(symbol)) {
                fromList = false;
            }
            if (fromList && ",".equals(symbol)) {
                return false;
            }
            if (SOURCES.contains(symbol) || i == 0 && "update".equals(symbol)) {
                int table = i + 1;
                if (!sql.identifier(table) || sql.is(table, "only") || sql.is(table, "lateral")) {
                    return false;
                }
                int last = sql.qualifiedNameEnd(table);
                if (sql.is(last + 1, "(")) {
                    return false;
                }
                int alias = last + (sql.is(last + 1, "as") ? 2 : 1);
                boolean hasAlias = usable(alias);
                String name = sql.name(last);
                columns.computeIfAbsent(name, ignored -> new LinkedHashSet<>());
                String key = hasAlias ? sql.name(alias) : name;
                if (aliases.putIfAbsent(key, name) != null) {
                    return false;
                }
                if (sources++ == 0) {
                    primary = name;
                }
                int end = hasAlias ? alias : last;
                for (int j = table; j <= end; j++) {
                    declarations.add(j);
                }
                i = end;
                fromList = true;
            } else if ("as".equals(symbol) && sql.identifier(i + 1)) {
                outputNames.add(sql.name(i + 1));
                declarations.add(i + 1);
            }
        }
        return sources > 0;
    }

    public boolean usable(int index) {
        return sql.identifier(index) && !RESERVED.contains(sql.symbol(index))
                && !BOUNDARIES.contains(sql.symbol(index)) && !SOURCES.contains(sql.symbol(index));
    }

    public void collectNames() {
        String clause = "";
        for (int i = 0; i < sql.size(); i++) {
            if (declarations.contains(i)) {
                continue;
            }
            String symbol = sql.symbol(i);
            if (sql.depth(i) == 0 && (BOUNDARIES.contains(symbol) || SOURCES.contains(symbol)
                    || "select".equals(symbol))) {
                clause = symbol;
                continue;
            }
            if (!sql.identifier(i) || sql.is(i - 1, ".") || sql.is(i - 1, "::")) {
                continue;
            }
            if (sql.is(i + 1, ".")) {
                String table = aliases.get(sql.name(i));
                if (table != null && sql.identifier(i + 2) && !sql.is(i + 3, "(") && !sql.is(i + 3, ".")) {
                    add(table, sql.name(i + 2));
                }
                continue;
            }
            if (sources == 1 && usable(i) && !sql.is(i + 1, "(") && !aliases.containsKey(sql.name(i))
                    && !outputNames.contains(sql.name(i)) && isBareColumn(i, clause)) {
                add(primary, sql.name(i));
            }
        }
    }

    public boolean isBareColumn(int i, String clause) {
        String left = sql.symbol(i - 1);
        String right = sql.symbol(i + 1);
        return switch (clause) {
            case "select", "returning" -> sql.depth(i) == 0
                    && (left.equals(clause) || left.equals("distinct") || left.equals("all") || left.equals(","))
                    && (right.equals(",") || right.equals("from") || right.equals("as") || right.equals("::")
                            || right.equals(";") || i + 1 == sql.size());
            case "where", "having", "set" -> COMPARISONS.contains(right)
                    || COMPARISONS.contains(left) && !sql.is(i + 1, "?");
            case "group", "order" -> sql.depth(i) == 0 && (left.equals("by") || left.equals(","));
            default -> false;
        };
    }

    public void add(String table, String column) {
        if (!column.isEmpty() && !SYSTEM_COLUMNS.contains(column)) {
            columns.computeIfAbsent(table, ignored -> new LinkedHashSet<>()).add(column);
        }
    }
}

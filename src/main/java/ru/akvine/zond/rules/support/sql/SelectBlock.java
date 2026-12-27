package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.RelationalQueries.Kind;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

/** Область имён и предложения ровно одного SELECT. Соседние ветви UNION имеют разные области. */
public final class SelectBlock {
    private static final Set<String> CLAUSES = Set.of("from", "where", "having", "window", "limit",
            "offset", "fetch", "qualify", "into", "returning", "for", "connect", "start");
    private static final Set<String> VALUE_TERMINATORS = Set.of(")", "end", "?", "null", "true", "false");
    private static final Set<String> ALIAS_EXCEPTIONS = Set.of("end", "null", "false", "true", "asc", "desc");

    public record Output(QuerySpan value, String alias) {
    }

    private final SelectDocument query;
    private final SqlTokens sql;
    private final int start;
    private final int end;
    private final Map<String, QuerySpan> clauses = new HashMap<>();
    private final List<Output> outputs = new ArrayList<>();
    private final SelectTables tables;

    public SelectBlock(SelectDocument query, int start, int end) {
        this.query = query;
        this.sql = query.sql();
        this.start = start;
        this.end = end;
        clauses();
        for (QuerySpan item : part("select").items(sql)) {
            outputs.add(output(item));
        }
        tables = new SelectTables(this);
    }

    private void clauses() {
        int begin = start + 1;
        if (sql.is(begin, "distinct") || sql.is(begin, "all")) {
            begin++;
            if (sql.is(begin, "on") && sql.is(begin + 1, "(")) {
                clauses.put("distinct", new QuerySpan(begin + 2, query.pair(begin + 1)));
                begin = query.pair(begin + 1) + 1;
            }
        }
        String current = "select";
        for (int i = begin; i < end; i++) {
            if (sql.is(i, "(")) {
                i = query.pair(i);
                continue;
            }
            String word = sql.symbol(i);
            boolean list = (word.equals("order") || word.equals("group")) && sql.is(i + 1, "by");
            if (sql.is(i - 1, ".") || !list && !CLAUSES.contains(word)) {
                continue;
            }
            if (word.equals("from") && sql.is(i - 1, "distinct")
                    || word.equals("fetch") && sql.is(i - 1, "join")) {
                continue;
            }
            clauses.putIfAbsent(current, new QuerySpan(begin, i));
            current = word;
            begin = i + (list ? 2 : 1);
        }
        clauses.putIfAbsent(current, new QuerySpan(begin, end));
    }

    private Output output(QuerySpan item) {
        int last = item.end() - 1;
        if (item.size() >= 2 && sql.identifier(last) && !ALIAS_EXCEPTIONS.contains(sql.symbol(last))) {
            if (sql.is(last - 1, "as")) {
                return new Output(new QuerySpan(item.start(), last - 1), sql.name(last));
            }
            if (VALUE_TERMINATORS.contains(sql.symbol(last - 1))
                    || (sql.identifier(last - 1) && !sql.is(last - 1, "collate"))
                    || sql.symbol(last - 1).matches("[0-9]+")) {
                return new Output(new QuerySpan(item.start(), last), sql.name(last));
            }
        }
        return new Output(item, "");
    }

    public OptionalInt width() {
        int width = 0;
        for (Output output : outputs) {
            QuerySpan value = output.value();
            if (value.empty()) {
                return OptionalInt.empty();
            }
            if (sql.is(value.end() - 1, "*")) {
                int expanded = tables.expand(value);
                if (expanded <= 0) {
                    return OptionalInt.empty();
                }
                width += expanded;
            } else {
                width++;
            }
        }
        return OptionalInt.of(width);
    }

    public QuerySpan resolveOutput(QuerySpan expression, boolean preferInput) {
        if (expression.size() != 1) {
            return expression;
        }
        String position = sql.symbol(expression.start());
        if (position.matches("[1-9][0-9]{0,5}")) {
            int index = Integer.parseInt(position) - 1;
            if (index < outputs.size()) {
                return outputs.get(index).value();
            }
        }
        if (sql.identifier(expression.start()) && (!preferInput || tables.column(expression) == null)) {
            String name = sql.name(expression.start());
            QuerySpan resolved = null;
            for (Output output : outputs) {
                if (output.alias().equals(name)) {
                    if (resolved != null) {
                        return QuerySpan.EMPTY;
                    }
                    resolved = output.value();
                }
            }
            if (resolved != null) {
                return resolved;
            }
        }
        return expression;
    }

    public boolean distinct() {
        return sql.is(start + 1, "distinct");
    }

    public boolean scalarLimit() {
        QuerySpan limit = part("limit");
        if (limit.size() == 1 && (limit.starts(sql, "1") || limit.starts(sql, "0"))) {
            return true;
        }
        QuerySpan fetch = part("fetch");
        return fetch.find(sql, "only") >= 0 && (sql.is(fetch.start() + 1, "1")
                || sql.is(fetch.start() + 1, "row") || sql.is(fetch.start() + 1, "rows"));
    }

    public QuerySpan part(String name) {
        return clauses.getOrDefault(name, QuerySpan.EMPTY);
    }

    public List<Output> outputs() {
        return outputs;
    }

    public SelectTables tables() {
        return tables;
    }

    public int start() {
        return start;
    }

    public int end() {
        return end;
    }

    public SqlTokens sql() {
        return sql;
    }

    public SelectDocument query() {
        return query;
    }

    public void report(Kind kind, String detail) {
        query.report(kind, detail);
    }
}

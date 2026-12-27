package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Выделяет источники FROM. Происхождение колонки устанавливается только при однозначном разрешении. */
public final class SelectTables {
    private static final Set<String> JOIN_WORDS = Set.of("left", "right", "full", "inner", "cross", "natural");
    private static final Set<String> RESERVED = Set.of("as", "on", "using", "tablesample", "with", "index",
            "natural", "partition", "pivot", "unpivot", "cross", "lateral", "only", "join");

    public enum Join {
        ROOT, INNER, LEFT, RIGHT, FULL, CROSS
    }

    public record Source(String alias, DbSchema.Table table, Join join, QuerySpan condition, boolean using) {
        public boolean declared(String name) {
            return table != null && table.findDeclaredColumn(name).isPresent();
        }
    }

    public record Column(Source source, String name) {
        public boolean known() {
            return source.declared(name);
        }

        public boolean mandatory() {
            return source.table() != null && source.table().findDeclaredColumn(name)
                    .map(DbSchema.Column::notNull).orElse(false);
        }

        public String qualified() {
            return source.alias() + "." + name;
        }
    }

    private final SelectBlock block;
    private final SqlTokens sql;
    private final List<Source> sources = new ArrayList<>();
    private final Map<String, Source> aliases = new LinkedHashMap<>();
    private final Set<String> nullable = new HashSet<>();
    private boolean incomplete;

    public SelectTables(SelectBlock block) {
        this.block = block;
        sql = block.sql();
        parse(block.part("from"));
    }

    private void parse(QuerySpan from) {
        int begin = from.start();
        Join join = Join.ROOT;
        for (int i = begin; i < from.end(); i++) {
            if (sql.is(i, "(")) {
                i = block.query().pair(i);
            } else if (sql.is(i, "join") || sql.is(i, ",")) {
                int boundary = i;
                Join next = Join.CROSS;
                if (sql.is(i, "join")) {
                    int modifier = sql.is(i - 1, "outer") ? i - 2 : i - 1;
                    next = switch (sql.symbol(modifier)) {
                        case "left" -> Join.LEFT;
                        case "right" -> Join.RIGHT;
                        case "full" -> Join.FULL;
                        case "cross" -> Join.CROSS;
                        default -> Join.INNER;
                    };
                    if (JOIN_WORDS.contains(sql.symbol(modifier))) {
                        boundary = modifier;
                    }
                    if (sql.is(boundary - 1, "natural") || sql.is(boundary, "natural")) {
                        incomplete = true;
                    }
                }
                add(begin, boundary, join);
                join = next;
                begin = i + 1;
            }
        }
        if (begin < from.end()) {
            add(begin, from.end(), join);
        }
    }

    private void add(int start, int end, Join join) {
        if (sql.is(start, "only") || sql.is(start, "lateral") || sql.is(start, "fetch")) {
            start++;
        }
        int after;
        String alias = "";
        DbSchema.Table table = null;
        if (sql.is(start, "(")) {
            after = block.query().pair(start) + 1;
        } else if (sql.identifier(start)) {
            int last = sql.qualifiedNameEnd(start);
            alias = sql.name(last);
            after = last + 1;
            if (sql.is(after, "(")) {
                after = block.query().pair(after) + 1;
            } else if (!sql.tokens().get(last).quoted()) {
                table = block.query().table(alias);
            }
        } else {
            incomplete = true;
            return;
        }
        if (sql.is(after, "as")) {
            after++;
        }
        if (after < end && sql.identifier(after) && !RESERVED.contains(sql.symbol(after))) {
            alias = sql.name(after++);
        }
        boolean using = after < end && sql.is(after, "using");
        if (alias.isEmpty() || aliases.containsKey(alias) || after < end && !using && !sql.is(after, "on")) {
            incomplete = true;
            return;
        }
        QuerySpan condition = after < end ? new QuerySpan(after + 1, end) : QuerySpan.EMPTY;
        if (join == Join.RIGHT || join == Join.FULL) {
            nullable.addAll(aliases.keySet());
        }
        if (join == Join.LEFT || join == Join.FULL) {
            nullable.add(alias);
        }
        Source source = new Source(alias, table, join, condition, using);
        sources.add(source);
        aliases.put(alias, source);
    }

    public Column column(QuerySpan expression) {
        QuerySpan value = expression.unwrap(block.query());
        if (incomplete || value.empty() || !sql.identifier(value.start())) {
            return null;
        }
        if (value.size() == 3 && sql.is(value.start() + 1, ".") && sql.identifier(value.start() + 2)) {
            Source source = aliases.get(sql.name(value.start()));
            if (source != null) {
                return new Column(source, sql.name(value.start() + 2));
            }
        }
        if (value.size() == 1) {
            String name = sql.name(value.start());
            Source owner = null;
            for (Source source : sources) {
                if (source.table() == null && sources.size() > 1) {
                    return null;
                }
                if (source.declared(name) || source.table() == null) {
                    if (owner != null) {
                        return null;
                    }
                    owner = source;
                }
            }
            if (owner != null) {
                return new Column(owner, name);
            }
        }
        return null;
    }

    public int expand(QuerySpan value) {
        if (incomplete) {
            return -1;
        }
        if (value.size() == 3 && sql.is(value.start() + 1, ".")) {
            Source source = aliases.get(sql.name(value.start()));
            return source == null || source.table() == null ? -1 : source.table().columns().size();
        }
        if (value.size() != 1) {
            return -1;
        }
        int count = 0;
        for (Source source : sources) {
            if (source.table() == null || source.using()) {
                return -1;
            }
            count += source.table().columns().size();
        }
        return count;
    }

    public boolean nullable(Source source) {
        return nullable.contains(source.alias());
    }

    public List<Source> sources() {
        return incomplete ? List.of() : sources;
    }
}

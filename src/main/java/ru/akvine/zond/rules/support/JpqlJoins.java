package ru.akvine.zond.rules.support;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Связи наружного JPQL-запроса. Для псевдонимов регистр не важен, для Java-свойств важен. */
public record JpqlJoins(SqlTokens sql, int select, int from, String entity, String root, List<Join> joins) {
    private static final Set<String> CLAUSES = Set.of("where", "order", "group", "having", "join", "left", "right",
            "inner", "outer", "full", "cross", "fetch", "limit", "offset", "on", "with", "union", "intersect", "except");
    private static final int MAX_JOINS = 64;

    public record Join(int start, int end, String owner, String attribute, String alias, boolean left,
                       boolean fetch, boolean predicate) {
        public String path() {
            return owner + "." + attribute;
        }
    }

    public static JpqlJoins parse(String query) {
        SqlTokens sql = SqlTokens.parse(query);
        int select = sql.command();
        if (!sql.singleStatement() || !(sql.is(select, "select") || sql.is(select, "from"))) {
            return null;
        }
        int from = sql.find(select, 0, "from");
        if (from < 0 || !sql.identifier(from + 1)) {
            return null;
        }
        int last = sql.qualifiedNameEnd(from + 1);
        String entity = original(sql, query, last);
        int name = sql.is(last + 1, "as") ? last + 2 : last + 1;
        if (!alias(sql, name)) {
            return null;
        }
        List<Join> joins = new ArrayList<>();
        for (int i = name + 1; i < sql.size(); i++) {
            if (sql.depth(i) != 0 || sql.is(i - 1, ".")) {
                continue;
            }
            if (sql.is(i, "union") || sql.is(i, "except") || sql.is(i, "intersect")) {
                return null;
            }
            if (!sql.is(i, "join")) {
                continue;
            }
            boolean fetch = sql.is(i + 1, "fetch");
            int owner = fetch ? i + 2 : i + 1;
            if (!sql.identifier(owner) || !sql.is(owner + 1, ".") || !sql.identifier(owner + 2)) {
                continue;
            }
            int attribute = sql.qualifiedNameEnd(owner);
            int after = attribute + 1;
            if (sql.is(after, "as")) {
                after++;
            }
            String alias = alias(sql, after) ? sql.symbol(after++) : "";
            boolean left = sql.is(i - 1, "left") || sql.is(i - 1, "outer") && sql.is(i - 2, "left");
            boolean predicate = sql.is(after, "on") || sql.is(after, "with");
            int end = after;
            while (predicate && sql.has(end) && (sql.depth(end) != 0 || end == after
                    || !CLAUSES.contains(sql.symbol(end)) || sql.is(end - 1, "."))) {
                end++;
            }
            if (joins.size() >= MAX_JOINS) {
                return null;
            }
            String path = query.substring(sql.tokens().get(owner + 2).start(), sql.tokens().get(attribute).end());
            joins.add(new Join(i, end, sql.symbol(owner), path, alias, left, fetch, predicate));
            i = end - 1;
        }
        return new JpqlJoins(sql, select, from, entity, sql.symbol(name), List.copyOf(joins));
    }

    public static boolean alias(SqlTokens sql, int index) {
        return sql.identifier(index) && !CLAUSES.contains(sql.symbol(index));
    }

    public static String original(SqlTokens sql, String query, int index) {
        SqlTokens.Token token = sql.tokens().get(index);
        return query.substring(token.start(), token.end());
    }

    /** Сущность может быть выбрана вместе со скалярами. Упоминание в count(e) или e.id её не выбирает. */
    public boolean missingOwner() {
        if (from <= select || joins.stream().noneMatch(Join::fetch)) {
            return false;
        }
        Set<String> selected = new HashSet<>();
        int first = sql.is(select + 1, "distinct") ? select + 2 : select + 1;
        if (!selectedAliases(first, from, 0, selected)) {
            return false;
        }
        for (Join join : joins) {
            if (join.fetch()) {
                if (!selected.contains(join.owner())) {
                    return true;
                }
                if (!join.alias().isEmpty()) {
                    selected.add(join.alias());
                }
            }
        }
        return false;
    }

    /** Аргумент конструктора DTO тоже может быть сущностью. Агрегаты не раскрываются как конструкторы. */
    public boolean selectedAliases(int start, int end, int depth, Set<String> selected) {
        if (depth > 8) {
            return false;
        }
        for (int i = start; i < end; i++) {
            if (sql.depth(i) != depth || i != start && !sql.is(i - 1, ",")) {
                continue;
            }
            if (sql.is(i, "new")) {
                int open = sql.qualifiedNameEnd(i + 1) + 1;
                int close = sql.close(open);
                if (close < 0 || close >= end || !selectedAliases(open + 1, close, depth + 1, selected)) {
                    return false;
                }
                i = close;
            } else if (sql.is(i, "object") || sql.is(i, "(") || sql.is(i, "*")) {
                return false;
            } else if (sql.identifier(i) && !sql.is(i + 1, ".") && !sql.is(i + 1, "(")) {
                selected.add(sql.symbol(i));
            }
        }
        return true;
    }

    public boolean grouped() {
        return sql.find(from + 1, 0, "group") >= 0 || sql.find(from + 1, 0, "having") >= 0;
    }

    public boolean distinctRoot(boolean explicitCount) {
        if (explicitCount) {
            return sql.is(select + 1, "count") && sql.is(select + 2, "(") && sql.is(select + 3, "distinct")
                    && sql.is(select + 4, root) && (sql.is(select + 5, ")") || sql.is(select + 5, ".")
                    && sql.is(select + 6, "id") && sql.is(select + 7, ")"));
        }
        return sql.is(select + 1, "distinct") && sql.is(select + 2, root) && select + 3 == from;
    }

    /** Счётчик не включает сортировку. Зависимость сохраняется в WHERE, последующих JOIN и проекции явного COUNT. */
    public boolean needed(Join join, boolean explicitCount) {
        int start = explicitCount ? select : from;
        for (int i = start; i < sql.size(); i++) {
            if (i == join.start()) {
                i = join.end() - 1;
                continue;
            }
            if (sql.depth(i) == 0 && sql.is(i, "order") && sql.is(i + 1, "by")) {
                break;
            }
            if (!join.alias().isEmpty() && sql.is(i, join.alias()) && !sql.is(i - 1, ".")) {
                return true;
            }
            if (sql.is(i, join.owner()) && sql.is(i + 1, ".")
                    && sql.symbol(i + 2).equalsIgnoreCase(join.attribute())) {
                return true;
            }
        }
        return false;
    }
}

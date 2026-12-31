package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.SelectTables.Column;
import ru.akvine.zond.rules.support.sql.SelectTables.Source;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Вывод о NULL по одной ветви не распространяется на альтернативу OR. */
public final class SelectPredicates {
    private static final Set<String> COMPARISONS = Set.of("=", "<", ">", "<=", ">=", "!=", "<>", "like", "ilike",
            "similar", "between", "in");
    private static final Set<String> STRICT = Set.of("lower", "upper", "trim", "ltrim", "rtrim", "abs", "length",
            "char_length", "octet_length", "floor", "ceil", "ceiling", "sqrt", "round");
    private static final Set<String> ARITHMETIC = Set.of("+", "-", "*", "/", "%");
    private static final int MAX_NESTING = 32;
    private final SelectBlock block;
    private final SqlTokens sql;

    public SelectPredicates(SelectBlock block) {
        this.block = block;
        sql = block.sql();
    }

    public boolean rejects(QuerySpan condition, Source source, boolean explicit) {
        return rejects(condition, source, "", explicit, 0);
    }

    public boolean nonNull(Column column) {
        if (column.mandatory() && !block.tables().nullable(column.source())) {
            return true;
        }
        if (rejects(block.part("where"), column.source(), column.name(), true, 0)) {
            return true;
        }
        for (Source joined : block.tables().sources()) {
            if (joined.join() == SelectTables.Join.INNER
                    && rejects(joined.condition(), column.source(), column.name(), true, 0)) {
                return true;
            }
        }
        return false;
    }

    private boolean rejects(QuerySpan condition, Source source, String name, boolean explicit, int depth) {
        if (condition.empty() || depth >= MAX_NESTING) {
            return false;
        }
        QuerySpan predicate = condition.unwrap(block.query());
        List<QuerySpan> alternatives = split(predicate, "or");
        if (alternatives.size() > 1) {
            for (QuerySpan alternative : alternatives) {
                if (!rejects(alternative, source, name, explicit, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        List<QuerySpan> terms = split(predicate, "and");
        if (terms.size() > 1) {
            for (QuerySpan term : terms) {
                if (rejects(term, source, name, explicit, depth + 1)) {
                    return true;
                }
            }
            return false;
        }
        int first = predicate.start();
        int last = predicate.end();
        if (predicate.find(sql, "case") >= 0 || predicate.find(sql, "or") >= 0) {
            return false;
        }
        if (sql.is(first, "not")) {
            QuerySpan negated = new QuerySpan(first + 1, last).unwrap(block.query());
            int nullTest = negated.find(sql, "is");
            if (nullTest > negated.start() && nullTest + 2 == negated.end() && sql.is(nullTest + 1, "null")) {
                return explicit && matches(new QuerySpan(negated.start(), nullTest), source, name);
            }
            // NOT UNKNOWN остаётся UNKNOWN только для отдельного сравнения.
            if (nullTest < 0 && negated.find(sql, "or") < 0 && negated.find(sql, "and") < 0
                    && negated.find(sql, "in") < 0) {
                return rejects(negated, source, name, explicit, depth + 1);
            }
            return false;
        }
        int is = predicate.find(sql, "is");
        if (is >= 0) {
            boolean notNull = is + 3 == last && sql.is(is + 1, "not") && sql.is(is + 2, "null");
            boolean distinct = is + 4 == last && sql.is(is + 1, "distinct")
                    && sql.is(is + 2, "from") && sql.is(is + 3, "null");
            return explicit && (notNull || distinct) && matches(new QuerySpan(first, is), source, name);
        }
        for (int i = first; i < last; i++) {
            if (sql.is(i, "(")) {
                i = block.query().pair(i);
            } else if (COMPARISONS.contains(sql.symbol(i))) {
                int left = sql.is(i - 1, "not") ? i - 1 : i;
                return strict(new QuerySpan(first, left), source, name, 0)
                        || !sql.is(i, "in") && !sql.is(i, "between")
                        && strict(new QuerySpan(i + 1, last), source, name, 0);
            }
        }
        return false;
    }

    /** Только выражения, в которых отсутствующая правая строка гарантирует NULL.
     * COALESCE, CONCAT, подзапросы и пользовательские функции не дают такой гарантии. */
    public boolean strict(QuerySpan operand, Source source, String name, int depth) {
        QuerySpan value = operand.withoutCast(block.query());
        if (value.empty() || value.size() > 256 || depth >= 12) {
            return false;
        }
        if (matches(value, source, name)) {
            return true;
        }
        int first = value.start();
        int last = value.end() - 1;
        if (STRICT.contains(sql.symbol(first)) && sql.is(first + 1, "(") && block.query().pair(first + 1) == last) {
            QuerySpan input = new QuerySpan(first + 2, last);
            return input.find(sql, ",") < 0 && strict(input, source, name, depth + 1);
        }
        if (value.find(sql, "case") >= 0 || value.find(sql, "select") >= 0) {
            return false;
        }
        for (int i = first; i < last; i++) {
            if (sql.depth(i) == sql.depth(first) && ARITHMETIC.contains(sql.symbol(i))) {
                return strict(new QuerySpan(first, i), source, name, depth + 1)
                        || strict(new QuerySpan(i + 1, value.end()), source, name, depth + 1);
            }
        }
        return false;
    }

    public boolean matches(QuerySpan operand, Source source, String name) {
        QuerySpan unwrapped = operand.withoutCast(block.query());
        Column column = block.tables().column(unwrapped);
        return column != null && column.source() == source && (name.isEmpty() || name.equals(column.name()));
    }

    public List<QuerySpan> split(QuerySpan predicate, String separator) {
        int begin = predicate.start();
        boolean between = false;
        List<QuerySpan> result = new ArrayList<>();
        for (int i = begin; i < predicate.end(); i++) {
            if (sql.is(i, "(")) {
                i = block.query().pair(i);
            } else if (sql.is(i, "case")) {
                return List.of(predicate);
            } else if (sql.is(i, "between")) {
                between = true;
            } else if (between && sql.is(i, "and")) {
                between = false;
            } else if (sql.is(i, separator)) {
                result.add(new QuerySpan(begin, i));
                begin = i + 1;
            }
        }
        result.add(new QuerySpan(begin, predicate.end()));
        return result;
    }

    /** Для скалярного SELECT учитываются только равенства с константой, параметром или внешней ссылкой. */
    public Set<String> fixedColumns(Source source) {
        Set<String> fixed = new HashSet<>();
        QuerySpan condition = block.part("where").unwrap(block.query());
        if (condition.empty() || condition.find(sql, "or") >= 0 || condition.find(sql, "case") >= 0) {
            return fixed;
        }
        for (QuerySpan term : split(condition, "and")) {
            QuerySpan test = term.unwrap(block.query());
            int equals = test.find(sql, "=");
            if (equals > test.start() && equals + 1 < test.end()) {
                QuerySpan left = new QuerySpan(test.start(), equals);
                QuerySpan right = new QuerySpan(equals + 1, test.end());
                fixed(source, left, right, fixed);
                fixed(source, right, left, fixed);
            }
        }
        return fixed;
    }

    private void fixed(Source source, QuerySpan key, QuerySpan value, Set<String> fixed) {
        Column column = block.tables().column(key);
        if (column == null || column.source() != source) {
            return;
        }
        value = value.withoutCast(block.query());
        int first = value.start();
        if (value.size() == 1 && (!sql.identifier(first) || sql.is(first, "true") || sql.is(first, "false"))
                || value.size() == 3 && sql.is(first + 1, ".") && sql.identifier(first)
                && sql.identifier(first + 2) && !source.alias().equals(sql.name(first))) {
            fixed.add(column.name());
        }
    }
}

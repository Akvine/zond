package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.rules.support.SqlTokens;

import java.util.ArrayList;
import java.util.List;

/** Разделяет условия на варианты, не раскрывая подзапросы и границы BETWEEN как AND.
 * При превышении лимита возвращается неизвестный предикат, а не произвольное подмножество путей. */
public final class PredicatePaths {
    private static final int MAX_NODES = 512;
    private static final int MAX_DEPTH = 16;
    private static final int MAX_PATHS = 32;
    private static final int MAX_TERMS = 64;
    private final SqlTokens sql;
    private int nodes;

    public PredicatePaths(SqlTokens sql) {
        this.sql = sql;
    }

    /** Каждый путь состоит из одновременных условий. Пустой список путей означает отсутствие доказательств. */
    public List<List<QuerySpan>> alternatives(QuerySpan expression) {
        nodes = 0;
        return expand(expression, 0);
    }

    public List<List<QuerySpan>> expand(QuerySpan expression, int depth) {
        QuerySpan condition = unwrap(sql, expression);
        if (condition.empty() || ++nodes > MAX_NODES || depth >= MAX_DEPTH) {
            return List.of();
        }
        List<QuerySpan> alternatives = new ArrayList<>();
        List<QuerySpan> terms = new ArrayList<>();
        int firstTerm = condition.start();
        int firstBranch = firstTerm;
        int level = sql.depth(firstTerm);
        boolean between = false;
        for (int i = firstTerm; i < condition.end(); i++) {
            if (sql.depth(i) != level) {
                continue;
            }
            if (sql.is(i, "case")) {
                return List.of();
            }
            if (sql.is(i, "between")) {
                between = true;
            } else if (sql.is(i, "and")) {
                if (!between) {
                    terms.add(new QuerySpan(firstTerm, i));
                    firstTerm = i + 1;
                }
                between = false;
            } else if (sql.is(i, "or")) {
                alternatives.add(new QuerySpan(firstBranch, i));
                firstBranch = i + 1;
            }
            if (terms.size() >= MAX_TERMS || alternatives.size() >= MAX_PATHS) {
                return List.of();
            }
        }
        if (!alternatives.isEmpty()) {
            alternatives.add(new QuerySpan(firstBranch, condition.end()));
            List<List<QuerySpan>> result = new ArrayList<>();
            for (QuerySpan alternative : alternatives) {
                List<List<QuerySpan>> paths = expand(alternative, depth + 1);
                if (paths.isEmpty() || result.size() + paths.size() > MAX_PATHS) {
                    return List.of();
                }
                result.addAll(paths);
            }
            return result;
        }
        if (terms.isEmpty()) {
            return List.of(List.of(condition));
        }
        terms.add(new QuerySpan(firstTerm, condition.end()));
        List<List<QuerySpan>> result = List.of(List.of());
        for (QuerySpan term : terms) {
            result = combine(result, expand(term, depth + 1));
            if (result.isEmpty()) {
                return List.of();
            }
        }
        return result;
    }

    public static List<List<QuerySpan>> combine(List<List<QuerySpan>> left, List<List<QuerySpan>> right) {
        if (left.isEmpty() || right.isEmpty() || left.size() > MAX_PATHS / right.size()) {
            return List.of();
        }
        List<List<QuerySpan>> output = new ArrayList<>(left.size() * right.size());
        for (List<QuerySpan> first : left) {
            for (List<QuerySpan> second : right) {
                if (first.size() + second.size() > MAX_TERMS) {
                    return List.of();
                }
                List<QuerySpan> row = new ArrayList<>(first.size() + second.size());
                row.addAll(first);
                row.addAll(second);
                output.add(row);
            }
        }
        return output;
    }

    public static QuerySpan unwrap(SqlTokens sql, QuerySpan range) {
        int begin = range.start();
        int end = range.end();
        while (end - begin > 1 && sql.is(begin, "(") && sql.is(end - 1, ")") && sql.close(begin) == end - 1) {
            begin++;
            end--;
        }
        return new QuerySpan(begin, end);
    }
}

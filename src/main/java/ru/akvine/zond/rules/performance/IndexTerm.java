package ru.akvine.zond.rules.performance;

import ru.akvine.zond.rules.files.IndexFilter;
import ru.akvine.zond.rules.performance.IndexRelations.Column;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.PredicatePaths;
import ru.akvine.zond.rules.support.sql.QuerySpan;

import java.util.List;
import java.util.Set;

/** Ограничение для одной таблицы. В равенстве двух колонок любая сторона может быть ключом для другой. */
public record IndexTerm(IndexOperand operand, Column joined, String literal, boolean allowsNull,
                        boolean usable, LikePrefix pattern) {
    private static final Set<String> COMPARE = Set.of("=", "<", ">", "<=", ">=", "is", "in", "between", "like", "ilike");

    public Column column() {
        return operand.column();
    }

    public static IndexTerm join(Column field, Column key) {
        return new IndexTerm(new IndexOperand(field, "", false, false), key, "", false, true, null);
    }

    public static List<IndexTerm> parse(QueryTexts.QueryText query, IndexRelations relations, SqlTokens sql,
                                        QuerySpan term) {
        for (int i = term.start() + 1; i < term.end() - 1; i++) {
            if (sql.depth(i) != sql.depth(term.start()) || !COMPARE.contains(sql.symbol(i)) || sql.is(i - 1, ".")) {
                continue;
            }
            IndexOperand left = IndexOperand.parse(relations, sql, new QuerySpan(term.start(), i), 0);
            QuerySpan value = PredicatePaths.unwrap(sql, new QuerySpan(i + 1, term.end()));
            if (sql.is(i, "like") || sql.is(i, "ilike")) {
                if (left.column() == null) {
                    return List.of();
                }
                LikePrefix pattern = LikePrefix.of(query, sql, i, value);
                if (left.operation().equals("cast") && !pattern.wildcard()) {
                    return List.of();
                }
                return List.of(new IndexTerm(left, null, "", false, sql.is(i, "like") && pattern.fixed(), pattern));
            }
            if (sql.is(i, "in") || sql.is(i, "between")) {
                if (left.column() == null || value.find(sql, "select") >= 0 || !fixedValues(relations, sql, value)) {
                    return List.of();
                }
                return List.of(new IndexTerm(left, null, "", false, true, null));
            }
            boolean nullSafe = sql.is(i, "is");
            if (nullSafe && sql.is(i + 1, "not") && sql.is(i + 2, "distinct") && sql.is(i + 3, "from")) {
                value = new QuerySpan(i + 4, term.end());
            } else if (nullSafe && sql.is(i + 1, "not")) {
                return List.of();
            }
            IndexOperand right = IndexOperand.parse(relations, sql, value, 0);
            if (left.column() != null && right.column() != null) {
                if (left.column().relation() == right.column().relation() || !sql.is(i, "=")) {
                    return List.of();
                }
                return List.of(new IndexTerm(left, right.column(), "", false, true, null),
                        new IndexTerm(right, left.column(), "", false, true, null));
            }
            if (left.constant() && right.column() != null) {
                value = PredicatePaths.unwrap(sql, new QuerySpan(term.start(), i));
                left = right;
            } else if (!right.constant() || left.column() == null) {
                return List.of();
            }
            boolean equal = sql.is(i, "=") || nullSafe;
            String literal = equal && value.size() == 1 ? IndexFilter.literal(sql, query.text(), value.start()) : "";
            if (value.size() == 1 && sql.is(value.start(), "null")) {
                if (!nullSafe) {
                    return List.of();
                }
                literal = IndexFilter.IS_NULL;
            }
            return List.of(new IndexTerm(left, null, literal, nullSafe && (literal.isEmpty()
                    || literal.equals(IndexFilter.IS_NULL)), true, null));
        }
        boolean negated = term.size() == 2 && term.starts(sql, "not");
        if (term.size() == 1 || negated || term.size() == 3 && sql.is(term.start() + 1, ".")) {
            IndexOperand flag = IndexOperand.parse(relations, sql, negated ? new QuerySpan(term.start() + 1, term.end())
                    : term, 0);
            if (flag.plain() && flag.column().declaration() != null && !flag.column().searchable()) {
                return List.of(new IndexTerm(flag, null, negated ? "false" : "true", false, true, null));
            }
        }
        return List.of();
    }

    public static boolean fixedValues(IndexRelations relations, SqlTokens sql, QuerySpan value) {
        int between = value.find(sql, "and");
        List<QuerySpan> items = between < 0 ? value.items(sql)
                : List.of(new QuerySpan(value.start(), between), new QuerySpan(between + 1, value.end()));
        return !items.isEmpty() && items.stream().allMatch(item -> IndexOperand.parse(relations, sql, item, 0).constant());
    }
}

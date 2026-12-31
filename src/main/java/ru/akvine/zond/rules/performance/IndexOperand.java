package ru.akvine.zond.rules.performance;

import ru.akvine.zond.rules.performance.IndexRelations.Column;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.PredicatePaths;
import ru.akvine.zond.rules.support.sql.QuerySpan;

import java.util.Set;

/** Операнд условия. Функция над параметром сохраняет обычный поиск по колонке с другой стороны. */
public record IndexOperand(Column column, String operation, boolean expressionIndex, boolean constant) {
    private static final Set<String> FUNCTIONS = Set.of("lower", "upper", "trim", "ltrim", "rtrim", "date",
            "year", "month", "day", "cast", "to_char", "to_date", "trunc", "date_format", "date_trunc",
            "substring", "substr", "left", "right", "abs", "round", "length", "char_length", "octet_length",
            "replace", "coalesce", "nvl", "ifnull", "concat", "floor", "ceil", "ceiling", "mod", "extract");
    private static final Set<String> LITERALS = Set.of("true", "false", "null", "current_date", "current_timestamp",
            "current_time", "localtimestamp", "now");
    private static final Set<String> ARITHMETIC = Set.of("+", "-", "*", "/", "%", "|");
    public static final IndexOperand CONSTANT = new IndexOperand(null, "", false, true);
    public static final IndexOperand UNKNOWN = new IndexOperand(null, "", false, false);

    public static IndexOperand parse(IndexRelations relations, SqlTokens sql, QuerySpan operand, int depth) {
        QuerySpan value = PredicatePaths.unwrap(sql, operand);
        int start = value.start();
        int last = value.end() - 1;
        if (depth >= 8 || value.empty() || value.size() > 256) {
            return UNKNOWN;
        }
        String head = sql.symbol(start);
        if (value.size() == 1) {
            if (LITERALS.contains(head) || head.startsWith("?") || head.startsWith(":")
                    || head.startsWith("#{") || !head.isEmpty() && Character.isDigit(head.charAt(0))) {
                return CONSTANT;
            }
        }
        if (value.size() == 2 && (head.equals("date") || head.equals("timestamp") || head.equals("time"))
                && sql.is(last, "?")) {
            return CONSTANT;
        }
        Column column = relations.column(value);
        if (column != null) {
            return new IndexOperand(column, "", false, false);
        }
        if (value.size() >= 3 && sql.is(last - 1, "::") && sql.identifier(last)) {
            IndexOperand input = parse(relations, sql, new QuerySpan(start, last - 1), depth + 1);
            // PostgreSQL приводит varchar к text при некоторых обычных строковых сравнениях.
            if (sql.is(last, "text") && input.column() != null && input.column().declaration() != null
                    && input.column().declaration().type().startsWith("varchar")) {
                return input;
            }
            return transformed("cast", input, false);
        }
        if (FUNCTIONS.contains(head) && sql.is(start + 1, "(") && sql.close(start + 1) == last) {
            QuerySpan parameters = new QuerySpan(start + 2, last);
            if (head.equals("cast") || head.equals("extract")) {
                int separator = parameters.find(sql, head.equals("cast") ? "as" : "from");
                if (separator <= parameters.start()) {
                    return UNKNOWN;
                }
                parameters = head.equals("cast") ? new QuerySpan(parameters.start(), separator)
                        : new QuerySpan(separator + 1, parameters.end());
            }
            IndexOperand input = CONSTANT;
            for (QuerySpan item : parameters.items(sql)) {
                IndexOperand argument = parse(relations, sql, item, depth + 1);
                input = combine(input, argument);
                if (input == UNKNOWN) {
                    return UNKNOWN;
                }
            }
            boolean unary = !head.equals("cast") && !head.equals("extract") && parameters.find(sql, ",") < 0;
            return transformed(head, input, unary);
        }
        for (int i = start; i < last; i++) {
            if (sql.depth(i) != sql.depth(start) || !ARITHMETIC.contains(sql.symbol(i))) {
                continue;
            }
            int next = sql.is(i, "|") && sql.is(i + 1, "|") ? i + 2 : i + 1;
            IndexOperand left = i == start ? CONSTANT : parse(relations, sql, new QuerySpan(start, i), depth + 1);
            IndexOperand right = parse(relations, sql, new QuerySpan(next, last + 1), depth + 1);
            return transformed(sql.symbol(i), combine(left, right), false);
        }
        return UNKNOWN;
    }

    /** Несколько полей одной строки вычисляются вместе. Для выражения по разным таблицам план зависит от порядка JOIN. */
    public static IndexOperand combine(IndexOperand left, IndexOperand right) {
        if (left.constant() || right.constant()) {
            return left.constant() ? right : left;
        }
        if (left.column() == null || right.column() == null || left.column().relation() != right.column().relation()) {
            return UNKNOWN;
        }
        return left.column().searchable() ? left : right;
    }

    public static IndexOperand transformed(String name, IndexOperand input, boolean unary) {
        if (input.column() == null) {
            return input;
        }
        return new IndexOperand(input.column(), name, unary && input.operation().isEmpty(), false);
    }

    public boolean plain() {
        return column != null && operation.isEmpty();
    }

    public boolean actionable() {
        if (column == null || operation.isEmpty()) {
            return false;
        }
        return switch (operation) {
            case "coalesce", "ifnull", "nvl", "concat", "+", "-", "*", "/", "%", "|" -> column.searchable();
            default -> true;
        };
    }
}

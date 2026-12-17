package ru.akvine.zond.rules.support;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/** Структурные ошибки команд. Проверки не зависят от наличия миграций в проекте. */
public final class SqlDml {
    private static final Set<String> COMPARISON = Set.of("=", "==", "!=", "<>", "<=", ">=", "<", ">");
    private static final Set<String> END_SELECT = Set.of("from", "where", "order", "group", "union", "returning", ";");
    private static final Set<String> PREDICATE = Set.of("where", "having", "on", "when");
    private static final Set<String> END_PREDICATE = Set.of("set", "select", "returning", "order", "limit",
            "group", "then", "values", "output");

    private SqlDml() {
    }

    public static Optional<String> invalidInsert(SqlTokens sql) {
        int command = sql.command();
        if (!sql.is(command, "insert") || !sql.is(command + 1, "into") || !sql.identifier(command + 2)) {
            return Optional.empty();
        }
        int open = sql.qualifiedNameEnd(command + 2) + 1;
        int close = sql.close(open);
        if (close <= open + 1 || !sql.singleStatement()) {
            return Optional.empty();
        }
        Set<String> columns = new HashSet<>();
        for (int i = open + 1; i < close; i += 2) {
            if (!sql.identifier(i) || i + 1 < close && !sql.is(i + 1, ",")) {
                return Optional.empty();
            }
            String column = sql.name(i);
            if (!columns.add(sql.tokens().get(i).value())) {
                return Optional.of("Колонка '" + column + "' указана в INSERT несколько раз");
            }
        }
        if (sql.is(close + 1, "select")) {
            return projection(sql, close + 2, columns.size());
        }
        if (!sql.is(close + 1, "values")) {
            return Optional.empty();
        }
        int row = 1;
        int start = close + 2;
        while (sql.is(start, "(")) {
            int end = sql.close(start);
            if (end < 0) {
                return Optional.empty();
            }
            int values = end == start + 1 ? 0 : 1;
            for (int i = start + 1; i < end; i++) {
                if (sql.depth(i) == 1 && sql.is(i, ",")) {
                    values++;
                }
            }
            if (columns.size() != values) {
                return Optional.of("В INSERT задано колонок " + columns.size() + ", в строке VALUES №" + row
                        + " значений " + values);
            }
            if (!sql.is(end + 1, ",")) {
                break;
            }
            start = end + 2;
            row++;
        }
        return Optional.empty();
    }

    public static Optional<String> projection(SqlTokens sql, int first, int expected) {
        int actual = 1;
        for (int i = first; i < sql.size(); i++) {
            if (sql.depth(i) != 0) {
                continue;
            }
            if (END_SELECT.contains(sql.symbol(i))) {
                break;
            }
            if (sql.is(i, "*") || sql.is(i, "into")) {
                return Optional.empty();
            }
            if (sql.is(i, ",")) {
                actual++;
            }
        }
        if (expected != actual) {
            return Optional.of("В INSERT задано колонок " + expected + ", а SELECT возвращает " + actual);
        }
        return Optional.empty();
    }

    public static Optional<String> nullComparison(SqlTokens sql) {
        if (!sql.singleStatement()) {
            return Optional.empty();
        }
        // В SET поле = NULL является присваиванием. У подзапроса внутри SET самостоятельный WHERE.
        Set<Integer> predicates = new HashSet<>();
        for (int i = 0; i < sql.size(); i++) {
            String symbol = sql.symbol(i);
            int depth = sql.depth(i);
            if (sql.is(i, ")")) {
                predicates.remove(depth + 1);
            }
            if (END_PREDICATE.contains(symbol)) {
                predicates.remove(depth);
            }
            if (PREDICATE.contains(symbol)) {
                predicates.add(depth);
            }
            if (predicates.isEmpty() || !COMPARISON.contains(symbol)
                    || !(sql.is(i + 1, "null") || sql.is(i - 1, "null"))) {
                continue;
            }
            String fix = switch (symbol) {
                case "=", "==" -> "Для проверки отсутствия значения используйте IS NULL";
                case "<>", "!=" -> "Для проверки наличия значения используйте IS NOT NULL";
                default -> "Задайте явное условие для отсутствующего значения";
            };
            return Optional.of("Сравнение через " + symbol + " с NULL в условии даёт UNKNOWN. " + fix);
        }
        return Optional.empty();
    }
}

package ru.akvine.zond.rules.support.hibernate;

import ru.akvine.zond.rules.support.SqlTokens;

import java.util.Set;

/** Проверяет каждое присваивание SET и сопоставляет столбцы и значения по позиции в кортежах. */
public record VersionAssignments(SqlTokens sql, String alias, String version) {
    private static final Set<String> END_SET = Set.of("where", "returning", "from", "order", "limit", "output", ";");
    private static final int MAX_EXPRESSION = 256;
    private static final int MAX_DEPTH = 16;

    public boolean preservesVersion(int first) {
        int start = first;
        for (int i = first; i <= sql.size(); i++) {
            boolean end = !sql.has(i) || sql.depth(i) == 0 && END_SET.contains(sql.symbol(i));
            if (!end && !(sql.depth(i) == 0 && sql.is(i, ","))) {
                continue;
            }
            if (!preservesAssignment(start, i)) {
                return false;
            }
            if (end) {
                return true;
            }
            start = i + 1;
        }
        return false;
    }

    public boolean preservesAssignment(int start, int end) {
        if (sql.is(start, "(")) {
            return tuple(start, end);
        }
        int last = sql.qualifiedNameEnd(start);
        return sql.identifier(start) && sql.is(last + 1, "=") && last + 2 < end
                && preservesColumn(start, last, last + 2, end);
    }

    public boolean tuple(int start, int end) {
        int leftEnd = sql.close(start);
        if (leftEnd < 0 || !sql.is(leftEnd + 1, "=")) {
            return false;
        }
        int right = leftEnd + 2;
        if (sql.is(right, "row")) {
            right++;
        }
        if (!sql.is(right, "(") || sql.close(right) != end - 1) {
            return false;
        }
        int column = start + 1;
        int value = right + 1;
        for (int i = value; i < end; i++) {
            if (i != end - 1 && !(sql.depth(i) == 1 && sql.is(i, ","))) {
                continue;
            }
            int last = sql.qualifiedNameEnd(column);
            if (!sql.identifier(column) || value == i || !preservesColumn(column, last, value, i)) {
                return false;
            }
            if (i == end - 1) {
                return last + 1 == leftEnd;
            }
            if (!sql.is(last + 1, ",")) {
                return false;
            }
            column = last + 2;
            value = i + 1;
        }
        return false;
    }

    public boolean preservesColumn(int column, int last, int value, int end) {
        if (!sql.name(last).equals(version)) {
            return true;
        }
        if (last > column && (last != column + 2 || !sql.name(column).equals(alias))) {
            return false;
        }
        return end - value <= MAX_EXPRESSION && unchanged(value, end, 0);
    }

    /** Неизвестная формула не доказывает ошибку. Учитываем только тождества и одинаковые ветви. */
    public boolean unchanged(int start, int end, int depth) {
        if (depth > MAX_DEPTH || start >= end) {
            return false;
        }
        while (sql.is(start, "(") && sql.close(start) == end - 1) {
            start++;
            end--;
        }
        if (sql.is(start, "case") && sql.is(end - 1, "end")) {
            return unchangedBranches(start + 1, end - 1, depth);
        }
        if (sql.is(start, "coalesce") && sql.close(start + 1) == end - 1) {
            return unchangedArguments(start + 2, end - 1, depth);
        }
        if (end == start + 1) {
            return sql.identifier(start) && sql.name(start).equals(version);
        }
        if (end == start + 3 && sql.is(start + 1, ".")) {
            return sql.name(start).equals(alias) && sql.name(start + 2).equals(version);
        }
        int operator = arithmeticOperator(start, end);
        if (operator <= start || operator + 1 >= end) {
            return false;
        }
        String op = sql.symbol(operator);
        String neutral = op.equals("+") || op.equals("-") ? "0" : "1";
        if (operator + 2 == end && sql.is(operator + 1, neutral)) {
            return unchanged(start, operator, depth + 1);
        }
        return operator == start + 1 && (op.equals("+") || op.equals("*")) && sql.is(start, neutral)
                && unchanged(operator + 1, end, depth + 1);
    }

    public int arithmeticOperator(int start, int end) {
        int product = -1;
        for (int i = end - 1; i > start; i--) {
            if (sql.depth(i) != sql.depth(start)) {
                continue;
            }
            if (sql.is(i, "+") || sql.is(i, "-")) {
                return i;
            }
            if (product < 0 && (sql.is(i, "*") || sql.is(i, "/"))) {
                product = i;
            }
        }
        return product;
    }

    public boolean unchangedArguments(int start, int end, int depth) {
        int argument = start;
        for (int i = start; i < end; i++) {
            if (sql.depth(i) == sql.depth(start) && sql.is(i, ",")) {
                if (!unchanged(argument, i, depth + 1)) {
                    return false;
                }
                argument = i + 1;
            }
        }
        return unchanged(argument, end, depth + 1);
    }

    public boolean unchangedBranches(int start, int end, int depth) {
        int result = -1;
        boolean fallback = false;
        for (int i = start; i < end; i++) {
            if (sql.depth(i) != sql.depth(start)) {
                continue;
            }
            if (sql.is(i, "case")) {
                return false;
            }
            if (sql.is(i, "then")) {
                result = i + 1;
            } else if (sql.is(i, "when") || sql.is(i, "else")) {
                if (result != -1 && !unchanged(result, i, depth + 1)) {
                    return false;
                }
                fallback = sql.is(i, "else");
                result = fallback ? i + 1 : -1;
            }
        }
        return fallback && unchanged(result, end, depth + 1);
    }
}

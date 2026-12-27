package ru.akvine.zond.rules.support.mongo;

import java.util.Set;

/** Подсказка об опечатке только для близкого известного оператора. Неизвестные расширения пропускаются. */
public final class MongoOperators {
    private static final Set<String> EXTENDED_JSON = Set.of("$oid", "$date", "$timestamp", "$regularExpression",
            "$binary", "$numberLong", "$numberInt", "$numberDouble", "$numberDecimal", "$minKey", "$maxKey",
            "$uuid", "$ref", "$id", "$db", "$code", "$scope", "$symbol", "$undefined");

    private MongoOperators() {
    }

    public static boolean confused(String op, Set<String> known) {
        if (!op.startsWith("$") || op.startsWith("$_") || op.length() < 3 || op.length() > 45
                || known.contains(op) || EXTENDED_JSON.contains(op)) {
            return false;
        }
        for (String expected : known) {
            if (near(op, expected)) {
                return true;
            }
        }
        return false;
    }

    private static boolean near(String first, String second) {
        int distance = first.length() - second.length();
        if (Math.abs(distance) > 1) {
            return false;
        }
        if (distance < 0) {
            return near(second, first);
        }
        int index = 0;
        while (index < second.length() && first.charAt(index) == second.charAt(index)) {
            index++;
        }
        if (distance > 0) {
            return first.regionMatches(index + 1, second, index, second.length() - index);
        }
        if (index >= first.length()) {
            return false;
        }
        if (first.regionMatches(index + 1, second, index + 1, first.length() - index - 1)) {
            return true;
        }
        return index + 1 < first.length() && first.charAt(index) == second.charAt(index + 1)
                && second.charAt(index) == first.charAt(index + 1)
                && first.regionMatches(index + 2, second, index + 2, first.length() - index - 2);
    }
}

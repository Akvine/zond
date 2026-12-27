package ru.akvine.zond.rules.support.deployment;

import java.util.List;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Пятикомпонентная форма Kubernetes. У Spring @Scheduled другое число полей и иной диапазон дня недели. */
public final class KubeCron {
    private static final Set<String> PRESETS = Set.of("@yearly", "@annually", "@monthly", "@weekly",
            "@daily", "@midnight", "@hourly");
    private static final Pattern DURATION = Pattern.compile("(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:ns|us|µs|μs|ms|s|m|h)");
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    private static final List<String> MONTHS = List.of(
            "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec");
    private static final List<String> DAYS = List.of("sun", "mon", "tue", "wed", "thu", "fri", "sat");
    private static final List<Field> FIELDS = List.of(new Field(0, 59, List.of()), new Field(0, 23, List.of()),
            new Field(1, 31, List.of()), new Field(1, 12, MONTHS), new Field(0, 6, DAYS));

    private KubeCron() {
    }

    public record Field(int lower, int upper, List<String> names) {
        public boolean valid(String text) {
            for (String part : text.split(",", -1)) {
                if (!range(part)) {
                    return false;
                }
            }
            return true;
        }

        private boolean range(String value) {
            String[] step = value.split("/", -1);
            if (step.length > 2 || step.length == 2 && number(step[1]) <= 0) {
                return false;
            }
            if (step[0].equals("*") || step[0].equals("?")) {
                return true;
            }
            String[] interval = step[0].split("-", -1);
            int start = index(interval[0]);
            int end = interval.length == 1 ? start : index(interval[1]);
            return interval.length <= 2 && start >= lower && start <= end && end <= upper;
        }

        private int index(String value) {
            int named = names.indexOf(value.toLowerCase(Locale.ROOT));
            return named < 0 ? number(value) : lower + named;
        }

        private int number(String value) {
            if (!DIGITS.matcher(value).matches()) {
                return -1;
            }
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException invalid) {
                return -1;
            }
        }
    }

    public static boolean valid(String expression) {
        if (expression.length() > 2_048) {
            return false;
        }
        if (expression.startsWith("@every ")) {
            return duration(expression.substring(7));
        }
        if (PRESETS.contains(expression)) {
            return true;
        }
        String[] parts = expression.trim().split("\\s+");
        if (parts.length != FIELDS.size()) {
            return false;
        }
        for (int i = 0; i < parts.length; i++) {
            if (!FIELDS.get(i).valid(parts[i])) {
                return false;
            }
        }
        return true;
    }

    private static boolean duration(String value) {
        if (value.isBlank()) {
            return false;
        }
        if (value.equals("0")) {
            return true;
        }
        int index = value.startsWith("+") || value.startsWith("-") ? 1 : 0;
        Matcher part = DURATION.matcher(value);
        while (index < value.length()) {
            if (!part.region(index, value.length()).lookingAt()) {
                return false;
            }
            index = part.end();
        }
        return index > 1;
    }
}

package ru.akvine.zond.rules.support;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Единственный неиспользованный ключ, отличающийся на один символ или перестановку соседей. */
public final class ParameterSpelling {
    private static final Pattern IDENTIFIER = Pattern.compile(":[\\p{L}_][\\p{L}\\p{N}_]{3,127}");

    private ParameterSpelling() {
    }

    public static Optional<String> similar(String missing, Set<String> required, Set<String> supplied) {
        if (!IDENTIFIER.matcher(missing).matches()) {
            return Optional.empty();
        }
        String best = null;
        for (String candidate : supplied) {
            if (required.contains(candidate) || !IDENTIFIER.matcher(candidate).matches()
                    || !oneEdit(missing, candidate)) {
                continue;
            }
            if (best != null) {
                return Optional.empty();
            }
            best = candidate;
        }
        return Optional.ofNullable(best);
    }

    private static boolean oneEdit(String left, String right) {
        if (Math.abs(left.length() - right.length()) > 1 || left.equals(right)) {
            return false;
        }
        if (left.length() > right.length()) {
            return oneEdit(right, left);
        }
        int first = 0;
        while (first < left.length() && left.charAt(first) == right.charAt(first)) {
            first++;
        }
        if (left.length() != right.length()) {
            return left.regionMatches(first, right, first + 1, left.length() - first);
        }
        if (left.regionMatches(first + 1, right, first + 1, left.length() - first - 1)) {
            return true;
        }
        return first + 1 < left.length() && left.charAt(first) == right.charAt(first + 1)
                && left.charAt(first + 1) == right.charAt(first)
                && left.regionMatches(first + 2, right, first + 2, left.length() - first - 2);
    }
}

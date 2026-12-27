package ru.akvine.zond.rules.support.routes;

import java.util.ArrayList;

import java.util.BitSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Непустое пересечение простых ограничений PathPattern. Два ряда позиций сопоставляются
 * по допустимым символам. Ограничения из исходников не передаются в Pattern.compile.
 */
public final class RouteConstraint {
    private static final int MAX_LENGTH = 256;
    private static final int MAX_STEPS = 96;
    private static final Pattern ATOM = Pattern.compile(
            "(\\\\[dw]|\\[[A-Za-z0-9_\\-]+]|[A-Za-z0-9_-])([?*+]|\\{[0-9]{1,3}(?:,[0-9]{0,3})?})?");
    private static final int EMPTY = 1;
    private static final int NON_EMPTY = 2;

    public record Step(BitSet alphabet, boolean optional, boolean repeat) {
    }

    private RouteConstraint() {
    }

    public static boolean overlaps(String left, String right) {
        if (left.isEmpty() || right.isEmpty() || left.equals(right)) {
            return true;
        }
        List<List<Step>> first = parse(left);
        if (first.isEmpty()) {
            return false;
        }
        List<List<Step>> second = parse(right);
        for (List<Step> one : first) {
            for (List<Step> two : second) {
                if (sharesWord(one, two)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<List<Step>> parse(String pattern) {
        if (pattern.length() > MAX_LENGTH) {
            return List.of();
        }
        List<List<Step>> variants = new ArrayList<>();
        int count = 0;
        for (String part : pattern.split("\\|", -1)) {
            List<Step> steps = new ArrayList<>();
            Matcher matcher = ATOM.matcher(part);
            int next = 0;
            while (next < part.length()) {
                matcher.region(next, part.length());
                if (!matcher.lookingAt()) {
                    return List.of();
                }
                BitSet symbols = alphabet(matcher.group(1));
                if (symbols.isEmpty() || !append(steps, symbols, matcher.group(2))) {
                    return List.of();
                }
                next = matcher.end();
            }
            count += steps.size();
            if (count > MAX_STEPS || steps.isEmpty()) {
                return List.of();
            }
            variants.add(steps);
        }
        return variants;
    }

    private static boolean append(List<Step> steps, BitSet symbols, String quantifier) {
        int min = 1;
        int max = 1;
        if (quantifier != null && quantifier.startsWith("{")) {
            String[] bounds = quantifier.substring(1, quantifier.length() - 1).split(",", -1);
            min = Integer.parseInt(bounds[0]);
            max = bounds.length == 1 ? min : bounds[1].isEmpty() ? -1 : Integer.parseInt(bounds[1]);
        } else if (quantifier != null) {
            min = quantifier.equals("+") ? 1 : 0;
            max = quantifier.equals("?") ? 1 : -1;
        }
        int size = max < 0 ? Math.max(1, min) : max;
        if (min > size || size + steps.size() > MAX_STEPS) {
            return false;
        }
        for (int index = 0; index < size; index++) {
            steps.add(new Step(symbols, index >= min, max < 0 && index == size - 1));
        }
        return true;
    }

    private static BitSet alphabet(String atom) {
        String chars = switch (atom) {
            case "\\d" -> "0-9";
            case "\\w" -> "0-9A-Za-z_";
            default -> atom.startsWith("[") ? atom.substring(1, atom.length() - 1) : atom;
        };
        BitSet symbols = new BitSet(128);
        for (int i = 0; i < chars.length(); i++) {
            char start = chars.charAt(i);
            if (i + 2 < chars.length() && chars.charAt(i + 1) == '-') {
                char end = chars.charAt(i + 2);
                if (start > end) {
                    return new BitSet();
                }
                symbols.set(start, end + 1);
                i += 2;
            } else {
                symbols.set(start);
            }
        }
        symbols.clear('/');
        return symbols;
    }

    private static boolean sharesWord(List<Step> left, List<Step> right) {
        int[][] reachable = new int[left.size() + 1][right.size() + 1];
        reachable[0][0] = EMPTY;
        for (int i = 0; i <= left.size(); i++) {
            Step a = i < left.size() ? left.get(i) : null;
            for (int j = 0; j <= right.size(); j++) {
                int state = reachable[i][j];
                if (state == 0) {
                    continue;
                }
                Step b = j < right.size() ? right.get(j) : null;
                if (a != null && a.optional()) {
                    reachable[i + 1][j] |= state;
                }
                if (b != null && b.optional()) {
                    reachable[i][j + 1] |= state;
                }
                if (a != null && b != null && a.alphabet().intersects(b.alphabet())) {
                    reachable[i + 1][j + 1] |= NON_EMPTY;
                    if (a.repeat()) {
                        reachable[i][j + 1] |= NON_EMPTY;
                    }
                    if (b.repeat()) {
                        reachable[i + 1][j] |= NON_EMPTY;
                    }
                }
            }
        }
        return (reachable[left.size()][right.size()] & NON_EMPTY) != 0;
    }
}

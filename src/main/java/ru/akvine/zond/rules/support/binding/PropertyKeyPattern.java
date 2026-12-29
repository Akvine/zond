package ru.akvine.zond.rules.support.binding;

import ru.akvine.zond.rules.files.ConfigKeys;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Ограниченный набор путей к свойству. Переменная занимает ровно один сегмент или индекс. */
public record PropertyKeyPattern(List<Part> parts) {
    private static final int MAX_LENGTH = 512;
    private static final int MAX_PARTS = 31;

    public record Part(String literal, int slot, boolean number) {
        public boolean fixed() {
            return slot < 0;
        }
    }

    public static PropertyKeyPattern text(String value) {
        return new PropertyKeyPattern(List.of(new Part(ConfigKeys.normalize(value), -1, false)));
    }

    public static PropertyKeyPattern hole(int slot, boolean numeric) {
        return new PropertyKeyPattern(List.of(new Part("", slot, numeric)));
    }

    public Optional<PropertyKeyPattern> append(PropertyKeyPattern right) {
        if (parts.size() + right.parts.size() > MAX_PARTS) {
            return Optional.empty();
        }
        List<Part> joined = new ArrayList<>(parts);
        int start = 0;
        if (parts.getLast().fixed() && right.parts.getFirst().fixed()) {
            String left = parts.getLast().literal();
            String next = right.parts.getFirst().literal();
            if (left.length() + next.length() > MAX_LENGTH) {
                return Optional.empty();
            }
            joined.set(parts.size() - 1, new Part(left + next, -1, false));
            start++;
        }
        joined.addAll(right.parts.subList(start, right.parts.size()));
        return Optional.of(new PropertyKeyPattern(List.copyOf(joined)));
    }

    public String prefix() {
        return parts.getFirst().literal();
    }

    public boolean usable() {
        if (prefix().isBlank() || prefix().length() > MAX_LENGTH) {
            return false;
        }
        for (int i = 1; i < parts.size(); i++) {
            if (parts.get(i).fixed()) {
                continue;
            }
            String previous = parts.get(i - 1).literal();
            String next = i + 1 == parts.size() ? "" : parts.get(i + 1).literal();
            if (previous.endsWith("[")) {
                if (!next.startsWith("]") || !parts.get(i).number()) {
                    return false;
                }
            } else if (!previous.endsWith(".") || !next.isEmpty() && !next.startsWith(".")) {
                return false;
            }
        }
        return true;
    }

    public boolean matches(String key) {
        if (parts.size() == 1) {
            return key.equals(prefix());
        }
        int start = 0;
        int[] positions = null;
        for (int i = 0; i < parts.size(); i++) {
            Part part = parts.get(i);
            if (part.fixed()) {
                if (!key.startsWith(part.literal(), start)) {
                    return false;
                }
                start += part.literal().length();
                continue;
            }
            int end = start;
            while (end < key.length()) {
                char next = key.charAt(end);
                if (next == '.' || next == '[' || next == ']') {
                    break;
                }
                if (part.number() && !Character.isDigit(next)) {
                    return false;
                }
                end++;
            }
            if (end == start) {
                return false;
            }
            if (parts.size() > 3) {
                if (positions == null) {
                    positions = new int[parts.size() * 2];
                }
                for (int j = 0; j < i; j++) {
                    if (parts.get(j).slot() == part.slot()
                            && (end - start != positions[j * 2 + 1]
                            || !key.regionMatches(start, key, positions[j * 2], end - start))) {
                        return false;
                    }
                }
                positions[i * 2] = start;
                positions[i * 2 + 1] = end - start;
            }
            start = end;
        }
        return start == key.length();
    }
}

package ru.akvine.zond.rules.support;

/** Модель двух разделителей строк. Регулярные выражения из проекта никогда не запускаются. */
public final class LineBreakPattern {
    public static final int CR = 1;
    public static final int LF = 2;
    public static final int BOTH = CR | LF;
    private static final int MAX_PATTERN_LENGTH = 192;
    private static final int UNKNOWN = -1;

    private LineBreakPattern() {
    }

    public static int present(String value) {
        return (value.indexOf('\r') >= 0 ? CR : 0) | (value.indexOf('\n') >= 0 ? LF : 0);
    }

    public static int literal(String pattern) {
        return pattern.length() == 1 ? present(pattern) : 0;
    }

    /** Учитывает только замену, которая сработает и на одиночном CR или LF в любой позиции. */
    public static int removedBy(String pattern) {
        if (pattern.isEmpty() || pattern.length() > MAX_PATTERN_LENGTH) {
            return 0;
        }
        if (pattern.startsWith("[") && pattern.lastIndexOf(']') >= 1) {
            int end = pattern.lastIndexOf(']');
            return repeatsOne(pattern.substring(end + 1)) ? characterClass(pattern.substring(1, end)) : 0;
        }
        if (pattern.contains("|")) {
            int removed = 0;
            for (String part : pattern.split("\\|", -1)) {
                int mask = single(part);
                if (mask <= 0) {
                    return 0;
                }
                removed |= mask;
            }
            return removed;
        }
        int mask = single(pattern);
        return Math.max(mask, 0);
    }

    public static int single(String pattern) {
        if (pattern.endsWith("+") || pattern.endsWith("*")) {
            pattern = pattern.substring(0, pattern.length() - 1);
        }
        return switch (pattern) {
            case "\\R", "\\p{Cntrl}", "\\p{javaWhitespace}", "\\p{Space}" -> BOTH;
            case "\\x0d", "\\x0D", "\\u000D", "\\u000d" -> CR;
            case "\\x0a", "\\x0A", "\\u000A", "\\u000a" -> LF;
            default -> pattern.length() == 2 && pattern.charAt(0) == '\\'
                    ? escaped(pattern.charAt(1)) : literal(pattern);
        };
    }

    public static boolean repeatsOne(String suffix) {
        return switch (suffix) {
            case "", "+", "*", "++", "*+", "{1,}", "{1}" -> true;
            default -> false;
        };
    }

    public static int characterClass(String body) {
        return Math.max(classMask(body), 0);
    }

    public static int classMask(String body) {
        boolean negate = body.startsWith("^");
        int start = negate ? 1 : 0;
        if (start >= body.length() || body.contains("&&")) {
            return UNKNOWN;
        }
        int mask = 0;
        for (int i = start; i < body.length(); i++) {
            char current = body.charAt(i);
            if (current == '[' || current == ']') {
                return UNKNOWN;
            }
            if (current == '\\') {
                if (++i == body.length()) {
                    return UNKNOWN;
                }
                int atom = escaped(body.charAt(i));
                if (atom == UNKNOWN) {
                    return UNKNOWN;
                }
                mask |= atom;
            } else if (current == '-' && i > start && i + 1 < body.length()) {
                // Диапазон с escape-последовательностью может включать управляющие символы.
                if (body.charAt(i - 1) < ' ' || body.charAt(i + 1) < ' ' || body.charAt(i + 1) == '\\'
                        || i >= 2 && body.charAt(i - 2) == '\\') {
                    return UNKNOWN;
                }
            } else if (current == '\r') {
                mask |= CR;
            } else if (current == '\n') {
                mask |= LF;
            }
        }
        return negate ? BOTH & ~mask : mask;
    }

    /** Только один повторяемый класс символов и необязательные границы полной строки. */
    public static int excludedByFullMatch(String pattern) {
        if (pattern.length() > MAX_PATTERN_LENGTH) {
            return 0;
        }
        String text = pattern.startsWith("^") ? pattern.substring(1) : pattern;
        if (text.endsWith("$")) {
            text = text.substring(0, text.length() - 1);
        }
        if (text.isEmpty()) {
            return BOTH;
        }
        int end;
        int allowed;
        if (text.startsWith("[")) {
            int close = text.lastIndexOf(']');
            if (close < 1) {
                return 0;
            }
            end = close + 1;
            allowed = classMask(text.substring(1, close));
        } else if (text.startsWith("\\") && text.length() > 1) {
            allowed = escaped(text.charAt(1));
            end = 2;
        } else if (text.startsWith(".")) {
            allowed = 0;
            end = 1;
        } else {
            return 0;
        }
        if (allowed == UNKNOWN) {
            return 0;
        }
        String quantifier = text.substring(end);
        if (!repeatsOne(quantifier) && !quantifier.equals("?")
                && !quantifier.matches("\\{[0-9]{1,9}(,[0-9]{0,9})?}")) {
            return 0;
        }
        return BOTH & ~allowed;
    }

    public static int escaped(char token) {
        return switch (token) {
            case 'r' -> CR;
            case 'n' -> LF;
            case 's', 'v', 'D', 'W', 'H' -> BOTH;
            case 'w', 'd', 'h', 'V', 'S', 't', 'f', 'a', 'e' -> 0;
            default -> Character.isLetterOrDigit(token) ? UNKNOWN : 0;
        };
    }
}

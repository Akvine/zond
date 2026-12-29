package ru.akvine.zond.rules.support;

/** Разбирает один символ или класс, проверяя членство только для CR и LF. */
public final class LineBreakCharacters {
    public static final int UNKNOWN = -1;
    public static final int MAX_NESTING = 8;
    private static final int BOTH = LineBreakPattern.BOTH;

    private LineBreakCharacters() {
    }

    /** Для диапазона нужны численные границы, для остальных классов достаточно двух битов. */
    public record Atom(int mask, int literal, int end) {
        public static Atom character(int value, int end) {
            return new Atom(range(value, value), value, end);
        }

        public static Atom group(int mask, int end) {
            return mask == UNKNOWN ? null : new Atom(mask, UNKNOWN, end);
        }
    }

    public static int range(int first, int last) {
        return (first <= '\r' && last >= '\r' ? LineBreakPattern.CR : 0)
                | (first <= '\n' && last >= '\n' ? LineBreakPattern.LF : 0);
    }

    public static Atom read(String pattern, int start, int depth) {
        if (depth > MAX_NESTING || start >= pattern.length()) {
            return null;
        }
        char current = pattern.charAt(start);
        if (current == '[') {
            return brackets(pattern, start + 1, depth + 1);
        }
        if (current != '\\') {
            return Character.isSurrogate(current) ? null : Atom.character(current, start + 1);
        }
        if (start + 1 >= pattern.length()) {
            return null;
        }
        char token = pattern.charAt(start + 1);
        int next = start + 2;
        return switch (token) {
            case 'r' -> Atom.character('\r', next);
            case 'n' -> Atom.character('\n', next);
            case 't' -> Atom.character('\t', next);
            case 'f' -> Atom.character('\f', next);
            case 'a' -> Atom.character(7, next);
            case 'e' -> Atom.character(27, next);
            case 's', 'v', 'D', 'W', 'H' -> Atom.group(BOTH, next);
            case 'w', 'd', 'h', 'V', 'S' -> Atom.group(0, next);
            case 'x', 'u' -> hex(pattern, next, token == 'x' ? 2 : 4);
            case 'p', 'P' -> property(pattern, next, token == 'P');
            default -> Character.isLetterOrDigit(token) ? null : Atom.character(token, next);
        };
    }

    public static Atom hex(String pattern, int start, int digits) {
        if (start + digits > pattern.length()) {
            return null;
        }
        int value = 0;
        for (int i = start; i < start + digits; i++) {
            int digit = Character.digit(pattern.charAt(i), 16);
            if (digit < 0) {
                return null;
            }
            value = value * 16 + digit;
        }
        return Atom.character(value, start + digits);
    }

    public static Atom property(String pattern, int start, boolean negate) {
        int end = pattern.indexOf('}', start);
        if (end < 0 || !pattern.startsWith("{", start)) {
            return null;
        }
        int mask = switch (pattern.substring(start + 1, end)) {
            case "C", "Cc", "Cntrl", "Space", "ASCII", "javaWhitespace", "javaISOControl",
                    "IsWhite_Space", "IsControl" -> BOTH;
            case "L", "Lu", "Ll", "Lt", "Lm", "Lo", "N", "Nd", "Nl", "No", "M", "P", "Z", "Zs", "Zl",
                    "Zp", "S", "Digit", "XDigit", "Print", "Graph", "Punct", "Alpha", "Alnum", "Lower",
                    "Upper", "Blank", "javaSpaceChar", "javaLetter", "javaDigit", "javaLetterOrDigit" -> 0;
            default -> UNKNOWN;
        };
        return mask == UNKNOWN ? null : Atom.group(negate ? BOTH & ~mask : mask, end + 1);
    }

    public static Atom brackets(String pattern, int start, int depth) {
        boolean negate = pattern.startsWith("^", start);
        int offset = negate ? start + 1 : start;
        int intersection = BOTH;
        int union = 0;
        boolean nonempty = false;
        while (offset < pattern.length()) {
            if (pattern.charAt(offset) == ']') {
                int mask = intersection & union;
                return nonempty ? Atom.group(negate ? BOTH & ~mask : mask, offset + 1) : null;
            }
            if (pattern.startsWith("&&", offset)) {
                if (!nonempty) {
                    return null;
                }
                intersection &= union;
                union = 0;
                nonempty = false;
                offset += 2;
                continue;
            }
            Atom atom = read(pattern, offset, depth);
            if (atom == null) {
                return null;
            }
            offset = atom.end();
            if (pattern.startsWith("-", offset) && !pattern.startsWith("-]", offset)) {
                Atom last = read(pattern, offset + 1, depth);
                if (last == null || atom.literal() < 0 || last.literal() < atom.literal()) {
                    return null;
                }
                union |= range(atom.literal(), last.literal());
                offset = last.end();
            } else {
                union |= atom.mask();
            }
            nonempty = true;
        }
        return null;
    }
}

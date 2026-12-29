package ru.akvine.zond.rules.support;

/** Модель двух разделителей строк. Регулярные выражения из проекта никогда не запускаются. */
public final class LineBreakPattern {
    public static final int CR = 1;
    public static final int LF = 2;
    public static final int BOTH = CR | LF;
    private static final int MAX_PATTERN_LENGTH = 192;
    private final String pattern;
    private int cursor;

    public LineBreakPattern(String pattern) {
        this.pattern = pattern;
    }

    public static int present(String value) {
        return (value.indexOf('\r') >= 0 ? CR : 0) | (value.indexOf('\n') >= 0 ? LF : 0);
    }

    public static int literal(String pattern) {
        return pattern.length() == 1 ? present(pattern) : 0;
    }

    /** Каждый одиночный CR или LF должен покрываться даже без соседей. */
    public static int removedBy(String pattern) {
        Coverage coverage = analyze(pattern);
        return coverage == null ? 0 : coverage.single();
    }

    /** При полном совпадении учитываются все допустимые символы, включая необязательные части. */
    public static int excludedByFullMatch(String pattern) {
        if (pattern.length() > MAX_PATTERN_LENGTH) {
            return 0;
        }
        String text = pattern.startsWith("^") ? pattern.substring(1) : pattern;
        if (text.endsWith("$") && !text.endsWith("\\$")) {
            text = text.substring(0, text.length() - 1);
        }
        Coverage coverage = analyze(text);
        return coverage == null ? 0 : BOTH & ~coverage.possible();
    }

    public static Coverage analyze(String pattern) {
        if (pattern.length() > MAX_PATTERN_LENGTH) {
            return null;
        }
        LineBreakPattern parser = new LineBreakPattern(pattern);
        if (parser.at("(?i)")) {
            parser.cursor += 4;
        }
        Coverage coverage = parser.alternatives(0);
        return parser.cursor == pattern.length() ? coverage : null;
    }

    /** single — гарантированное поглощение одиночного символа, possible — все возможные символы. */
    public record Coverage(int single, int possible, boolean nullable) {
        public static Coverage atom(int mask) {
            return new Coverage(mask, mask, false);
        }

        public Coverage either(Coverage other) {
            // В Java левая пустая альтернатива может помешать поиску справа (например, x*|\R).
            return new Coverage(nullable ? single : single | other.single,
                    possible | other.possible, nullable || other.nullable);
        }

        public Coverage then(Coverage other) {
            // Совпадение последовательности в общем случае зависит от соседних символов.
            return new Coverage(0, possible | other.possible, nullable && other.nullable);
        }
    }

    public Coverage alternatives(int depth) {
        if (depth > LineBreakCharacters.MAX_NESTING) {
            return null;
        }
        Coverage union = null;
        do {
            Coverage sequence = null;
            while (cursor < pattern.length() && !at(")") && !at("|")) {
                Coverage atom = atom(depth);
                Coverage term = atom == null ? null : quantified(atom);
                if (term == null) {
                    return null;
                }
                sequence = sequence == null ? term : sequence.then(term);
            }
            if (sequence == null) {
                sequence = new Coverage(0, 0, true);
            }
            union = union == null ? sequence : union.either(sequence);
        } while (take("|"));
        return union;
    }

    public Coverage atom(int depth) {
        if (take("(")) {
            if (at("?") && !take("?:")) {
                return null;
            }
            Coverage nested = alternatives(depth + 1);
            return take(")") ? nested : null;
        }
        if (take("\\R")) {
            return Coverage.atom(BOTH);
        }
        if (take(".")) {
            return Coverage.atom(0);
        }
        if ("^$*+?{}]".indexOf(pattern.charAt(cursor)) >= 0) {
            return null;
        }
        LineBreakCharacters.Atom token = LineBreakCharacters.read(pattern, cursor, 0);
        if (token == null) {
            return null;
        }
        cursor = token.end();
        return Coverage.atom(token.mask());
    }

    public Coverage quantified(Coverage atom) {
        int minimum;
        int maximum = Integer.MAX_VALUE;
        if (take("*") || take("?")) {
            minimum = 0;
        } else if (take("+")) {
            minimum = 1;
        } else if (take("{")) {
            minimum = number();
            if (!take(",")) {
                maximum = minimum;
            } else if (!at("}")) {
                maximum = number();
            }
            if (minimum < 0 || maximum < minimum || !take("}")) {
                return null;
            }
        } else {
            return atom;
        }
        boolean reluctant = take("?");
        if (!reluctant) {
            take("+");
        }
        boolean consumesOne = maximum > 0 && minimum <= 1 && (minimum != 0 || !reluctant);
        return new Coverage(consumesOne ? atom.single() : 0, maximum > 0 ? atom.possible() : 0,
                minimum == 0 || atom.nullable());
    }

    public int number() {
        int start = cursor;
        int result = 0;
        while (cursor < pattern.length() && pattern.charAt(cursor) >= '0' && pattern.charAt(cursor) <= '9') {
            if (cursor - start >= 9) {
                return -1;
            }
            result = result * 10 + pattern.charAt(cursor++) - '0';
        }
        return cursor == start ? -1 : result;
    }

    public boolean at(String part) {
        return pattern.startsWith(part, cursor);
    }

    public boolean take(String part) {
        if (!at(part)) {
            return false;
        }
        cursor += part.length();
        return true;
    }
}

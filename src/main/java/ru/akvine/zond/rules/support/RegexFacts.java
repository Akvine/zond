package ru.akvine.zond.rules.support;

import java.util.Optional;

/**
 * Границы для простых регулярных выражений. Входной шаблон не выполняется.
 * Неизвестные конструкции, обратные ссылки и чрезмерную вложенность оставляем без вывода.
 */
public final class RegexFacts {
    private static final int MAX_PATTERN = 2048;
    private static final int MAX_NESTING = 24;
    private static final int LIMIT = 1_000_000;
    private static final Facts EMPTY = new Facts(0, 0, 0, false, 0, true, false, -1, DigitRuns.EMPTY, DecimalFields.TEXT);
    private final String pattern;
    private final char delimiter;
    private int cursor;
    private int groups;

    private RegexFacts(String pattern, char delimiter) {
        this.pattern = pattern;
        this.delimiter = delimiter;
    }

    /** Верхняя граница серии десятичных цифр, включая стык двух частей выражения. */
    public record DigitRuns(int prefix, int suffix, int longest, boolean canBeAllDigits, long maximum) {
        public static final DigitRuns EMPTY = new DigitRuns(0, 0, 0, true, 0);
        public static final DigitRuns DIGIT = digit(9);
        public static final DigitRuns BREAK = new DigitRuns(0, 0, 0, false, 0);

        public static DigitRuns digit(int maximum) {
            return new DigitRuns(1, 1, 1, true, maximum);
        }

        // Верхняя оценка для текста, состоящего только из цифр. Long.MAX_VALUE также означает переполнение.
        private static long concatenate(long left, long right, int width) {
            if (left == 0) {
                return right;
            }
            if (width > 18) {
                return Long.MAX_VALUE;
            }
            long shifted = left;
            for (int i = 0; i < width; i++) {
                if (shifted > Long.MAX_VALUE / 10) {
                    return Long.MAX_VALUE;
                }
                shifted *= 10;
            }
            return shifted > Long.MAX_VALUE - right ? Long.MAX_VALUE : shifted + right;
        }

        public DigitRuns then(DigitRuns next) {
            int head = canBeAllDigits ? capped(longest + next.prefix) : prefix;
            int tail = next.canBeAllDigits ? capped(next.longest + suffix) : next.suffix;
            int across = capped(suffix + next.prefix);
            return new DigitRuns(head, tail, Math.max(across, Math.max(longest, next.longest)),
                    canBeAllDigits && next.canBeAllDigits, concatenate(maximum, next.maximum, next.longest));
        }

        public DigitRuns either(DigitRuns other) {
            return new DigitRuns(Math.max(prefix, other.prefix), Math.max(suffix, other.suffix),
                    Math.max(longest, other.longest), canBeAllDigits || other.canBeAllDigits,
                    Math.max(maximum, other.maximum));
        }

        public DigitRuns repeat(int minimum, int times) {
            if (times == 0) {
                return EMPTY;
            }
            if (canBeAllDigits) {
                int length = capped((long) times * longest);
                long bound = maximum;
                for (int i = 1; i < times && bound > 0 && bound < Long.MAX_VALUE; i++) {
                    bound = concatenate(bound, maximum, longest);
                }
                return new DigitRuns(length, length, length, true, bound);
            }
            int across = times == 1 ? longest : Math.max(longest, capped(suffix + prefix));
            return new DigitRuns(prefix, suffix, across, minimum == 0, Long.MAX_VALUE);
        }
    }

    /** Проверяет, что между двумя разделителями нельзя получить пустое поле или текст с посторонними символами. */
    public record DecimalFields(boolean supported, boolean startsWithSeparator, boolean endsWithSeparator) {
        private static final DecimalFields TEXT = new DecimalFields(true, false, false);
        private static final DecimalFields SEPARATOR = new DecimalFields(true, true, true);
        private static final DecimalFields INVALID = new DecimalFields(false, false, false);

        private DecimalFields then(DecimalFields next, boolean nullable, boolean nextNullable) {
            if (!supported || !next.supported || endsWithSeparator && next.startsWithSeparator) {
                return INVALID;
            }
            return edges(startsWithSeparator || nullable && next.startsWithSeparator,
                    next.endsWithSeparator || nextNullable && endsWithSeparator);
        }

        private DecimalFields either(DecimalFields other) {
            if (!supported || !other.supported) {
                return INVALID;
            }
            return edges(startsWithSeparator || other.startsWithSeparator, endsWithSeparator || other.endsWithSeparator);
        }

        private DecimalFields repeat(int times) {
            if (times == 0) {
                return TEXT;
            }
            return times > 1 && startsWithSeparator && endsWithSeparator ? INVALID : this;
        }

        private static DecimalFields edges(boolean first, boolean last) {
            if (first == last) {
                return first ? SEPARATOR : TEXT;
            }
            return new DecimalFields(true, first, last);
        }

        public boolean complete() {
            return supported && !startsWithSeparator && !endsWithSeparator;
        }
    }

    public record Count(int minimum, int maximum) {
    }

    /** retained — минимальное число разделителей, после которых гарантированно останется текст. */
    public record Facts(int length, int separators, int retained, boolean hasText, int maximumSeparators,
                        boolean digits, boolean requiresDigit, long firstGroupMaximum, DigitRuns runs, DecimalFields fields) {
        public boolean canSeparate() {
            return maximumSeparators > 0;
        }

        /** Только необходимые условия. Совпадение по этим признакам не доказывает matches. */
        public boolean canMatch(String text) {
            if (length > text.length()) {
                return false;
            }
            if (digits) {
                return (runs.longest() == LIMIT || text.length() <= runs.longest())
                        && text.chars().allMatch(c -> c >= '0' && c <= '9');
            }
            return !requiresDigit || text.chars().anyMatch(c -> c >= '0' && c <= '9');
        }

        public boolean numericFirstGroup() {
            return firstGroupMaximum >= 0;
        }

        public Facts then(Facts next) {
            int kept = next.hasText ? capped((long) separators + next.retained) : retained;
            return new Facts(capped((long) length + next.length), capped((long) separators + next.separators),
                    kept, hasText || next.hasText, capped((long) maximumSeparators + next.maximumSeparators),
                    digits && next.digits, requiresDigit || next.requiresDigit,
                    Math.max(firstGroupMaximum, next.firstGroupMaximum), runs.then(next.runs),
                    fields.then(next.fields, length == 0, next.length == 0));
        }

        public Facts either(Facts other) {
            return new Facts(Math.min(length, other.length), Math.min(separators, other.separators),
                    Math.min(retained, other.retained), hasText && other.hasText,
                    Math.max(maximumSeparators, other.maximumSeparators), digits && other.digits,
                    requiresDigit && other.requiresDigit, numericFirstGroup() && other.numericFirstGroup()
                            ? Math.max(firstGroupMaximum, other.firstGroupMaximum) : -1,
                    runs.either(other.runs), fields.either(other.fields));
        }

        public Facts repeat(Count count) {
            int minimum = count.minimum();
            int maximum = capped((long) maximumSeparators * count.maximum());
            DigitRuns repeated = runs.repeat(minimum, count.maximum());
            if (minimum == 0) {
                return new Facts(0, 0, 0, false, maximum, digits, false, -1, repeated, fields.repeat(count.maximum()));
            }
            return new Facts(capped((long) length * minimum), capped((long) separators * minimum),
                    hasText ? capped((long) separators * (minimum - 1) + retained) : 0,
                    hasText, maximum, digits, requiresDigit, firstGroupMaximum, repeated, fields.repeat(count.maximum()));
        }
    }

    public static Optional<Facts> analyze(String pattern, char delimiter) {
        if (pattern == null || pattern.length() > MAX_PATTERN) {
            return Optional.empty();
        }
        RegexFacts parser = new RegexFacts(pattern, delimiter);
        Facts facts = parser.alternatives(0);
        return parser.cursor == pattern.length() ? Optional.ofNullable(facts) : Optional.empty();
    }

    private static int capped(long amount) {
        return (int) Math.min(amount, LIMIT);
    }

    private Facts alternatives(int depth) {
        if (depth > MAX_NESTING) {
            return null;
        }
        Facts result = null;
        for (;;) {
            Facts sequence = EMPTY;
            while (cursor < pattern.length() && !at(')') && !at('|')) {
                Facts term = term(depth);
                if (term == null) {
                    return null;
                }
                Count count = repetitions();
                if (count == null) {
                    return null;
                }
                sequence = sequence.then(term.repeat(count));
            }
            result = result == null ? sequence : result.either(sequence);
            if (!take('|')) {
                return result;
            }
        }
    }

    private Facts term(int depth) {
        if (take('(')) {
            boolean capture = !take('?');
            if (!capture && !take(':')) {
                return null;
            }
            boolean first = capture && ++groups == 1;
            Facts content = alternatives(depth + 1);
            if (content == null || !take(')')) {
                return null;
            }
            if (first && content.digits && content.length > 0) {
                return new Facts(content.length, content.separators, content.retained, content.hasText,
                        content.maximumSeparators, true, content.requiresDigit, content.runs.maximum(), content.runs, content.fields);
            }
            return content;
        }
        if (take('[')) {
            return characterClass();
        }
        if (take('\\')) {
            if (cursor >= pattern.length()) {
                return null;
            }
            char escape = pattern.charAt(cursor++);
            return switch (escape) {
                case 'd' -> character(false, Character.isDigit(delimiter), true);
                case 's' -> character(false, Character.isWhitespace(delimiter) || Character.isSpaceChar(delimiter), false);
                default -> Character.isLetterOrDigit(escape) ? null : literal(escape);
            };
        }
        char current = pattern.charAt(cursor++);
        if (Character.isSurrogate(current)) {
            return null;
        }
        return switch (current) {
            case '^', '$' -> EMPTY;
            case '.' -> new Facts(1, 0, 0, false, 1, false, false, -1, DigitRuns.DIGIT, DecimalFields.INVALID);
            case '*', '+', '?', '{', '}', ']' -> null;
            default -> literal(current);
        };
    }

    /** Только явные символы и диапазоны ASCII. Пересечения и вложенные классы оставляем неизвестными. */
    public Facts characterClass() {
        boolean negate = take('^');
        int start = cursor;
        int highest = -1;
        boolean digits = !negate;
        boolean separator = !negate;
        boolean contains = false;
        while (cursor < pattern.length() && !at(']')) {
            int from = classCharacter();
            int to = from;
            if (at('-') && cursor + 1 < pattern.length() && pattern.charAt(cursor + 1) != ']') {
                cursor++;
                to = classCharacter();
            }
            if (from < 0 || from > to) {
                return null;
            }
            digits &= from >= '0' && to <= '9';
            if (from <= '9' && to >= '0') {
                highest = Math.max(highest, Math.min(to, '9') - '0');
            }
            separator &= from == delimiter && to == delimiter;
            contains |= from <= delimiter && delimiter <= to;
        }
        if (cursor == start || !take(']')) {
            return null;
        }
        DigitRuns runs = negate ? DigitRuns.DIGIT : highest >= 0 ? DigitRuns.digit(highest) : DigitRuns.BREAK;
        return character(separator, negate != contains, digits, runs);
    }

    public int classCharacter() {
        if (cursor >= pattern.length()) {
            return -1;
        }
        char value = pattern.charAt(cursor++);
        if (value == '\\' && cursor < pattern.length()) {
            char escaped = pattern.charAt(cursor++);
            return escaped > 127 || Character.isLetterOrDigit(escaped) ? -1 : escaped;
        }
        return value > 127 || value == '[' || value == ']' || value == '\\' || value == '&' ? -1 : value;
    }

    private Facts literal(char value) {
        boolean separator = value == delimiter;
        return character(separator, separator, value >= '0' && value <= '9',
                Character.isDigit(value) ? DigitRuns.digit(Character.digit(value, 10)) : DigitRuns.BREAK);
    }

    private Facts character(boolean separator, boolean possible, boolean digit) {
        return character(separator, possible, digit, digit ? DigitRuns.DIGIT : DigitRuns.BREAK);
    }

    private Facts character(boolean separator, boolean possible, boolean digit, DigitRuns run) {
        return new Facts(1, separator ? 1 : 0, 0, !possible, possible ? 1 : 0, digit, digit, -1, run,
                separator ? DecimalFields.SEPARATOR : digit ? DecimalFields.TEXT : DecimalFields.INVALID);
    }

    private Count repetitions() {
        Count count;
        if (take('?')) {
            count = new Count(0, 1);
        } else if (take('*')) {
            count = new Count(0, LIMIT);
        } else if (take('+')) {
            count = new Count(1, LIMIT);
        } else if (take('{')) {
            int minimum = number();
            int maximum = minimum;
            if (take(',')) {
                maximum = at('}') ? LIMIT : number();
            }
            if (minimum < 0 || maximum < minimum || !take('}')) {
                return null;
            }
            count = new Count(minimum, maximum);
        } else {
            return new Count(1, 1);
        }
        if (!take('?')) {
            take('+');
        }
        return count;
    }

    private int number() {
        int start = cursor;
        int value = 0;
        while (cursor < pattern.length() && pattern.charAt(cursor) >= '0' && pattern.charAt(cursor) <= '9') {
            value = capped(value * 10L + pattern.charAt(cursor++) - '0');
        }
        return start == cursor ? -1 : value;
    }

    private boolean at(char value) {
        return cursor < pattern.length() && pattern.charAt(cursor) == value;
    }

    private boolean take(char value) {
        if (!at(value)) {
            return false;
        }
        cursor++;
        return true;
    }
}

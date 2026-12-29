package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.FullMatchChecks;
import ru.akvine.zond.rules.support.InclusiveArrayBound;
import ru.akvine.zond.rules.support.LocalTypes;

import java.math.BigInteger;

/**
 * Верхняя граница модуля числа из полного совпадения с шаблоном. Разбирает только последовательности
 * из знака, цифр и диапазонов ASCII. Шаблон проекта не исполняется, повторения не разворачиваются.
 */
public final class RadixPattern {
    private static final int PATTERN_LIMIT = 2048;
    private static final int TOO_WIDE = Long.SIZE + 1;
    private final String pattern;
    private final int radix;
    private int cursor;

    public RadixPattern(String pattern, int radix) {
        this.pattern = pattern;
        this.radix = radix;
    }

    public static boolean safe(MethodCallExpr parse, Expression input, int radix) {
        return safeAt(parse, input, radix, parse);
    }

    public static boolean safeAt(MethodCallExpr parse, Expression input, int radix, Node site) {
        Node declared = LocalTypes.findDeclaration(input).orElse(null);
        if (!InclusiveArrayBound.stable(declared)
                || LocalTypes.declaredType(declared).filter("String"::equals).isEmpty()) {
            return false;
        }
        return new FullMatchChecks(regex -> new RadixPattern(regex, radix)
                .fits(NumberParsers.limit(parse), NumberParsers.unsigned(parse)), true).proven(site, declared);
    }

    public boolean fits(String positiveLimit, boolean unsigned) {
        cursor = 0;
        if (pattern.length() > PATTERN_LIMIT || radix < Character.MIN_RADIX || radix > Character.MAX_RADIX) {
            return false;
        }
        if (!take("^")) {
            take("\\A");
        }
        boolean negative = take("-") || take("[-]") || take("\\-");
        boolean both = !negative && (take("[+-]") || take("[-+]"));
        if (unsigned && (negative || both)) {
            return false;
        }
        boolean signed = negative || both || take("[+]") || take("\\+");
        boolean optional = signed && take("?");
        BigInteger limit = new BigInteger(positiveLimit);
        if (negative && !optional) {
            // Отрицательная граница на единицу дальше от нуля.
            limit = limit.add(BigInteger.ONE);
        }
        String maximum = limit.toString(radix);
        StringBuilder digits = new StringBuilder(maximum.length());
        boolean required = false;
        while (cursor < pattern.length() && !take("$") && !take("\\z")) {
            int largest = largestDigit();
            if (largest < 0 || largest >= radix) {
                return false;
            }
            Repetitions count = repetitions();
            if (count == null) {
                return false;
            }
            required |= count.minimum() > 0;
            if (digits.isEmpty() && largest == 0) {
                continue;
            }
            if (count.maximum() > maximum.length() - digits.length()) {
                return false;
            }
            for (int i = 0; i < count.maximum(); i++) {
                digits.append(Character.forDigit(largest, radix));
            }
        }
        return required && cursor == pattern.length()
                && (digits.length() < maximum.length() || digits.toString().compareTo(maximum) <= 0);
    }

    public int largestDigit() {
        if (take("\\d")) {
            return 9;
        }
        if (!take("[")) {
            return digit();
        }
        int largest = -1;
        while (cursor < pattern.length() && !pattern.startsWith("]", cursor)) {
            int low = digit();
            if (low < 0) {
                return -1;
            }
            int high = low;
            if (take("-")) {
                char start = pattern.charAt(cursor - 2);
                high = digit();
                if (high < low || group(start) != group(pattern.charAt(cursor - 1))) {
                    return -1;
                }
            }
            largest = Math.max(largest, high);
        }
        return take("]") ? largest : -1;
    }

    public int digit() {
        if (cursor >= pattern.length()) {
            return -1;
        }
        char current = pattern.charAt(cursor++);
        return current <= 127 ? Character.digit(current, radix) : -1;
    }

    public static int group(char symbol) {
        if (Character.isDigit(symbol)) {
            return 0;
        }
        return Character.isUpperCase(symbol) ? 1 : 2;
    }

    public Repetitions repetitions() {
        if (take("?")) {
            return new Repetitions(0, 1);
        }
        if (take("+")) {
            return new Repetitions(1, TOO_WIDE);
        }
        if (take("*")) {
            return new Repetitions(0, TOO_WIDE);
        }
        if (!take("{")) {
            return new Repetitions(1, 1);
        }
        int minimum = number();
        int maximum = minimum;
        if (take(",")) {
            maximum = pattern.startsWith("}", cursor) ? TOO_WIDE : number();
        }
        return minimum >= 0 && maximum >= minimum && take("}") ? new Repetitions(minimum, maximum) : null;
    }

    public int number() {
        int start = cursor;
        int value = 0;
        while (cursor < pattern.length()) {
            char current = pattern.charAt(cursor);
            if (current < '0' || current > '9') {
                break;
            }
            value = Math.min(TOO_WIDE, value * 10 + current - '0');
            cursor++;
        }
        return cursor == start ? -1 : value;
    }

    public boolean take(String token) {
        if (!pattern.startsWith(token, cursor)) {
            return false;
        }
        cursor += token.length();
        return true;
    }

    public record Repetitions(int minimum, int maximum) {
    }
}

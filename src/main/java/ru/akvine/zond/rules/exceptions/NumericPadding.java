package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.DecimalSizeChecks;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Optional;

/** Дополнение строки цифрами слева и справа. Для parseLong в системе с основанием 2 безопасны 63 бита. */
public final class NumericPadding {
    private static final String COMMONS = "org.apache.commons.lang3.StringUtils";
    private static final int MAX_STEPS = 6;
    private static final int MAX_FOLDED_WIDTH = 128;

    private NumericPadding() {
    }

    public static Optional<String> constant(Expression value) {
        if (!(value instanceof MethodCallExpr call) || !isPad(call)) {
            return Optional.empty();
        }
        return constant(call, MAX_STEPS);
    }

    private static Optional<String> constant(MethodCallExpr call, int depth) {
        if (depth == 0) {
            return Optional.empty();
        }
        Long size = ConstantOperations.number(call.getArgument(1));
        if (size == null || size > MAX_FOLDED_WIDTH) {
            return Optional.empty();
        }
        Expression base = Nodes.unwrap(call.getArgument(0));
        Optional<String> value = base instanceof MethodCallExpr inner && isPad(inner)
                ? constant(inner, depth - 1) : NumericText.literal(base);
        if (value.isEmpty() || value.get().length() >= size) {
            return value;
        }
        String fill = padding(call.getArgument(2));
        if (fill.length() != 1) {
            return Optional.empty();
        }
        // Размер выделения ограничен константой анализатора независимо от входной программы.
        String extra = fill.repeat(size.intValue() - value.get().length());
        return Optional.of(call.getNameAsString().equals("leftPad") ? extra + value.get() : value.get() + extra);
    }

    public static String padding(Expression value) {
        Expression fill = Nodes.unwrap(value);
        return fill.isCharLiteralExpr() ? String.valueOf(fill.asCharLiteralExpr().asChar())
                : NumericText.literal(fill).orElse("");
    }

    public static boolean safe(MethodCallExpr parse, Expression value, long radix) {
        if (radix < Character.MIN_RADIX || radix > Character.MAX_RADIX || !(value instanceof MethodCallExpr call)
                || !isPad(call)) {
            return false;
        }
        return digits(call, (int) radix, safeWidth(parse, (int) radix), false, MAX_STEPS);
    }

    /** Сколько произвольных цифр без знака поместится даже при максимальном значении каждой из них. */
    public static int safeWidth(MethodCallExpr parse, int radix) {
        if (radix < Character.MIN_RADIX || radix > Character.MAX_RADIX) {
            return 0;
        }
        boolean unsignedLong = NumberParsers.kind(parse).equals("parseUnsignedLong");
        long maximum = unsignedLong ? -1L : NumericText.maximum(parse);
        if ((radix & (radix - 1)) == 0) {
            int bits = Long.SIZE - Long.numberOfLeadingZeros(maximum);
            return bits / Integer.numberOfTrailingZeros(radix);
        }
        return Long.toUnsignedString(maximum, radix).length() - 1;
    }

    private static boolean digits(Expression value, int radix, int width, boolean nonEmpty, int depth) {
        if (depth == 0) {
            return false;
        }
        if (!(value instanceof MethodCallExpr call) || !isPad(call)) {
            return NumericText.literal(value).filter(text -> (nonEmpty || !text.isEmpty()) && text.length() <= width
                    && text.chars().allMatch(c -> Character.digit(c, radix) >= 0)).isPresent();
        }
        String fill = padding(call.getArgument(2));
        if (fill.length() != 1 || Character.digit(fill.charAt(0), radix) < 0) {
            return false;
        }
        Expression length = Nodes.unwrap(call.getArgument(1));
        Long size = ConstantOperations.number(length);
        if (size == null ? !smallWidth(length, width) : size > width) {
            return false;
        }
        return digits(Nodes.unwrap(call.getArgument(0)), radix, width, nonEmpty || size != null && size > 0, depth - 1);
    }

    private static boolean smallWidth(Expression length, int width) {
        return length instanceof MethodCallExpr parse && parse.getNameAsString().equals("parseInt")
                && parse.getArguments().size() == 1 && MethodCalls.isStaticCallOn(parse, "java.lang.Integer")
                && DecimalSizeChecks.decimalText(parse.getArgument(0), parse, width);
    }

    public static boolean isPad(MethodCallExpr call) {
        return (call.getNameAsString().equals("leftPad") || call.getNameAsString().equals("rightPad"))
                && call.getArguments().size() == 3 && MethodCalls.isStaticCallOn(call, COMMONS);
    }
}

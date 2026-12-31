package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.List;
import java.util.Set;

/** Точные значения и диапазоны целочисленных функций JDK для потока данных и правил стоимости. */
public final class IntegerFunctions {
    private static final Set<String> COUNTS = Set.of("bitCount", "numberOfLeadingZeros", "numberOfTrailingZeros");

    private IntegerFunctions() {
    }

    public static IntegralRange range(MethodCallExpr call) {
        return result(call, List.of());
    }

    public static IntegralRange result(MethodCallExpr call, List<FlowValue> args) {
        String method = call.getNameAsString();
        if (method.equals("nextInt") || method.equals("nextLong") || method.equals("getAsInt")
                || method.equals("getAsLong") || method.equals("orElseThrow")) {
            return RandomRanges.result(call, args);
        }
        if (method.equals("floorMod") && call.getArguments().size() == 2
                && (LibrarySymbols.qualified(call, "java.lang.Math")
                || LibrarySymbols.qualified(call, "java.lang.StrictMath"))) {
            return modulus(call, args);
        }
        if (call.getArguments().size() != 1 || !method.equals("signum") && !COUNTS.contains(method)) {
            return null;
        }
        boolean wide = LibrarySymbols.qualified(call, "java.lang.Long");
        if (!wide && !LibrarySymbols.qualified(call, "java.lang.Integer")) {
            return null;
        }
        FlowValue input = args.isEmpty() ? FlowValue.unknown() : args.getFirst();
        if (method.equals("signum")) {
            return input.numeric() ? IntegralRange.of(Long.signum(input.min()), Long.signum(input.max()), false)
                    : IntegralRange.of(-1, 1, false);
        }
        if (!input.isConstant()) {
            return IntegralRange.of(0, wide ? Long.SIZE : Integer.SIZE, false);
        }
        long n = input.min();
        int count = switch (method) {
            case "bitCount" -> wide ? Long.bitCount(n) : Integer.bitCount((int) n);
            case "numberOfLeadingZeros" -> wide ? Long.numberOfLeadingZeros(n) : Integer.numberOfLeadingZeros((int) n);
            default -> wide ? Long.numberOfTrailingZeros(n) : Integer.numberOfTrailingZeros((int) n);
        };
        return IntegralRange.constant(count, false);
    }

    private static IntegralRange modulus(MethodCallExpr call, List<FlowValue> args) {
        long divisor;
        boolean wide;
        if (args.size() == 2 && args.getLast().isConstant()) {
            divisor = args.getLast().min();
            wide = args.getLast().range().wide();
        } else {
            Object value = ConstantValues.evaluate(LocalTypes.initialExpression(call.getArgument(1))).orElse(null);
            if (!(value instanceof Long number)) {
                return null;
            }
            divisor = number;
            String type = LocalTypes.typeOf(call.getArgument(1)).orElse("");
            wide = type.equals("long") || type.equals("Long") || divisor > Integer.MAX_VALUE || divisor < Integer.MIN_VALUE;
        }
        if (divisor == 0) {
            return null;
        }
        if (!args.isEmpty() && args.getFirst().isConstant()) {
            return IntegralRange.constant(Math.floorMod(args.getFirst().min(), divisor), wide);
        }
        return divisor > 0 ? IntegralRange.of(0, divisor - 1, wide) : IntegralRange.of(divisor + 1, 0, wide);
    }
}

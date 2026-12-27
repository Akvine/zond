package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.money.DecimalValues;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

public final class FinanceFacts {
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");
    private static final Set<String> MONEY = Set.of("Money", "FastMoney", "RoundedMoney");
    private static final String MONETA = "org.javamoney.moneta.";

    private FinanceFacts() {
    }

    public static boolean decimal(MethodCallExpr call) {
        return call.getScope().filter(DecimalValues::decimal).isPresent();
    }

    public static Optional<BigDecimal> amount(Expression value) {
        BigDecimal decimal = DecimalValues.amount(value);
        if (decimal != null) {
            return Optional.of(decimal);
        }
        Object primitive = DecimalValues.primitive(value);
        if (primitive instanceof Long integer) {
            return Optional.of(BigDecimal.valueOf(integer));
        }
        if (primitive instanceof Double number && Double.isFinite(number)) {
            return Optional.of(BigDecimal.valueOf(number));
        }
        return Optional.empty();
    }

    public static String currency(Expression value) {
        Expression current = DecimalValues.source(value);
        for (int step = 0; step < 6 && current instanceof MethodCallExpr call; step++) {
            if (Evidence.named(call, "of") && call.getArguments().size() == 2) {
                String type = Evidence.receiver(call);
                String simple = type.startsWith(MONETA) ? type.substring(MONETA.length()) : type;
                return MONEY.contains(simple) && LibrarySymbols.on(call, MONETA + simple)
                        ? currencyCode(call.getArgument(1)) : "";
            }
            if (call.getScope().isEmpty() || !Evidence.named(call, "abs", "negate", "plus", "multiply", "divide",
                    "scaleByPowerOfTen", "stripTrailingZeros")) {
                break;
            }
            current = DecimalValues.source(call.getScope().orElseThrow());
        }
        return "";
    }

    private static String currencyCode(Expression argument) {
        Expression source = DecimalValues.source(argument);
        if (source instanceof MethodCallExpr call && Evidence.named(call, "getCurrency")
                && LibrarySymbols.on(call, "javax.money.Monetary") && !call.getArguments().isEmpty()) {
            source = call.getArgument(0);
        }
        Object name = DecimalValues.primitive(source);
        return name instanceof String text && CURRENCY.matcher(text).matches() ? text : "";
    }

    public static String rounding(MethodCallExpr call) {
        if (call.getArguments().isEmpty()) {
            return "";
        }
        RoundingMode rounding = DecimalValues.rounding(call.getArgument(call.getArguments().size() - 1));
        return rounding == null || rounding == RoundingMode.UNNECESSARY ? "" : rounding.name();
    }
}

package ru.akvine.zond.rules.support.money;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantOperations.Exact;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Set;

public final class DecimalArithmetic {
    private static final Set<String> HANDLED = Set.of("ArithmeticException", "RuntimeException", "Exception", "Throwable");
    private static final Set<String> CONVERSIONS = Set.of("byteValueExact", "shortValueExact", "intValueExact",
            "longValueExact", "toBigIntegerExact");

    private DecimalArithmetic() {
    }

    public static void inspect(Review scan) {
        scan.calls("setScale", "divide", "divideToIntegralValue", "remainder", "divideAndRemainder",
                "intValueExact", "longValueExact", "shortValueExact", "byteValueExact", "toBigIntegerExact")
                .forEach(call -> {
                    Exact result = exact(call);
                    if (result == Exact.ZERO_DIVISOR && active(call)) {
                        scan.report(call, "Делитель BigDecimal равен нулю");
                    } else if (result == Exact.ROUNDING && active(call)) {
                        String reason = CONVERSIONS.contains(call.getNameAsString())
                                ? "Точное преобразование невозможно из-за дробной части или выхода за диапазон"
                                : "Для результата требуется округление, но операция его запрещает";
                        scan.report(call, reason);
                    }
                });
    }

    public static boolean active(Node node) {
        return !CodeContexts.isCaught(node, HANDLED)
                && Nodes.enclosingCallable(node).filter(scope -> ConstantValues.isUnreachable(node, scope)).isEmpty();
    }

    public static boolean uncertainDivision(MethodCallExpr call) {
        if (!Evidence.named(call, "divide") || call.getScope().isEmpty() || call.getArguments().isEmpty()
                || call.getArguments().size() > 2 || !unlimited(call) || !active(call)) {
            return false;
        }
        return exact(call) == Exact.UNKNOWN && decimalOperation(call);
    }

    private static boolean unlimited(MethodCallExpr call) {
        if (call.getArguments().size() == 1) {
            return true;
        }
        MathContext context = DecimalValues.context(call.getArgument(1));
        return context != null && context.getPrecision() == 0;
    }

    private static boolean decimalOperation(MethodCallExpr call) {
        Expression receiver = call.getScope().orElseThrow();
        if (DecimalValues.decimal(receiver)) {
            return true;
        }
        // У неизвестного результата вложенного вызова тип уточняем по делителю.
        return receiver.isMethodCallExpr() && LocalTypes.typeOf(receiver).isEmpty()
                && DecimalValues.decimal(call.getArgument(0));
    }

    public static Exact exact(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return Exact.UNKNOWN;
        }
        int count = call.getArguments().size();
        try {
            BigDecimal left = DecimalValues.amount(call.getScope().orElseThrow());
            if (count == 0 && left != null && CONVERSIONS.contains(call.getNameAsString())) {
                convert(left, call.getNameAsString());
                return Exact.SAFE;
            }
            if (count == 0 || count > 3) {
                return Exact.UNKNOWN;
            }
            if (Evidence.named(call, "setScale")) {
                if (left == null || count > 2) {
                    return Exact.UNKNOWN;
                }
                Integer places = DecimalValues.scale(call.getArgument(0));
                RoundingMode rounding = count == 1 ? RoundingMode.UNNECESSARY : DecimalValues.rounding(call.getArgument(1));
                if (places == null || rounding == null) {
                    return Exact.UNKNOWN;
                }
                left.setScale(places, rounding);
                return Exact.SAFE;
            }
            if (!Evidence.named(call, "divide", "divideToIntegralValue", "remainder", "divideAndRemainder")) {
                return Exact.UNKNOWN;
            }
            BigDecimal divisor = DecimalValues.amount(call.getArgument(0));
            if (divisor == null) {
                return Exact.UNKNOWN;
            }
            if (divisor.signum() == 0) {
                return left != null || decimalOperation(call) ? Exact.ZERO_DIVISOR : Exact.UNKNOWN;
            }
            if (!Evidence.named(call, "divide")) {
                return Exact.UNKNOWN;
            }
            if (left == null) {
                if (count <= 2 && unlimited(call)) {
                    // Если 1 / d имеет конечную десятичную запись, это верно и для любого десятичного x / d.
                    return terminating(divisor) ? Exact.SAFE : Exact.UNKNOWN;
                }
                return Exact.UNKNOWN;
            }
            return DecimalValues.divide(call, left, divisor) != null ? Exact.SAFE : Exact.UNKNOWN;
        } catch (ArithmeticException impossible) {
            return Exact.ROUNDING;
        }
    }

    private static boolean terminating(BigDecimal divisor) {
        try {
            BigDecimal.ONE.divide(divisor);
            return true;
        } catch (ArithmeticException repeating) {
            return false;
        }
    }

    public static void lossy(Review scan) {
        scan.calls("intValue", "longValue", "shortValue", "byteValue", "toBigInteger")
                .filter(call -> call.getScope().isPresent() && call.getArguments().isEmpty())
                .forEach(call -> {
                    BigDecimal amount = DecimalValues.amount(call.getScope().orElseThrow());
                    if (amount == null || Nodes.enclosingCallable(call)
                            .filter(scope -> ConstantValues.isUnreachable(call, scope)).isPresent()) {
                        return;
                    }
                    String method = call.getNameAsString();
                    try {
                        convert(amount, method);
                    } catch (ArithmeticException loss) {
                        String reason = amount.stripTrailingZeros().scale() > 0
                                ? "отбросит ненулевую дробную часть" : "не сохранит старшие биты числа";
                        scan.report(call, method + "() " + reason + ". Уточните округление и диапазон типа "
                                + "либо проверьте результат через " + method + "Exact()");
                    }
                });
    }

    private static void convert(BigDecimal value, String method) {
        switch (method) {
            case "longValue", "longValueExact" -> value.longValueExact();
            case "intValue", "intValueExact" -> value.intValueExact();
            case "shortValue", "shortValueExact" -> value.shortValueExact();
            case "byteValue", "byteValueExact" -> value.byteValueExact();
            case "toBigInteger", "toBigIntegerExact" -> value.toBigIntegerExact();
            default -> throw new IllegalArgumentException(method);
        }
    }
}

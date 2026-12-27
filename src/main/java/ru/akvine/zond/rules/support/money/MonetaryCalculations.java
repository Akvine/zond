package ru.akvine.zond.rules.support.money;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.FinanceFacts;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

public final class MonetaryCalculations {
    private static final Pattern PERCENT = Pattern.compile("(?i).*percent(age)?");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private MonetaryCalculations() {
    }

    public static void premature(Review scan) {
        scan.calls("setScale").filter(MonetaryCalculations::rounded).forEach(call -> {
            BigDecimal initial = DecimalValues.amount(call.getScope().orElseThrow());
            BigDecimal scaled = DecimalValues.amount(call);
            if (initial != null && scaled != null && initial.compareTo(scaled) == 0) {
                return;
            }
            boolean intermediate = uses(call).stream().anyMatch(next -> Evidence.named(next, "multiply", "divide")
                    && !next.getArguments().isEmpty() && !minorUnits(call, next));
            if (intermediate) {
                scan.report(call, "Уточните, нужно ли округлить значение только после расчёта");
            }
        });
    }

    private static boolean minorUnits(MethodCallExpr rounded, MethodCallExpr calculation) {
        BigDecimal factor = DecimalValues.amount(calculation.getArgument(0));
        if (factor == null) {
            return false;
        }
        if (factor.abs().compareTo(BigDecimal.ONE) == 0) {
            return true;
        }
        Integer scale = DecimalValues.scale(rounded.getArgument(0));
        if (scale == null || scale < 0 || !Evidence.named(calculation, "multiply")
                || factor.compareTo(BigDecimal.ONE.movePointRight(scale)) != 0) {
            return false;
        }
        return uses(calculation).stream().anyMatch(call -> Evidence.named(call, "longValue", "intValue",
                "longValueExact", "intValueExact", "toBigInteger", "toBigIntegerExact"));
    }

    public static void inconsistent(Review scan) {
        scan.calls("setScale").filter(MonetaryCalculations::rounded)
                .forEach(call -> Evidence.method(call).ifPresent(owner -> inconsistent(scan, call, owner)));
    }

    private static void inconsistent(Review scan, MethodCallExpr call, MethodDeclaration method) {
        ValueOrigins origins = new ValueOrigins(method);
        Expression receiver = call.getScope().orElseThrow();
        String mode = FinanceFacts.rounding(call);
        Evidence.inside(method).filter(other -> Evidence.named(other, "setScale") && Evidence.before(other, call))
                .filter(MonetaryCalculations::rounded)
                .filter(other -> origins.same(receiver, other.getScope().orElseThrow())
                        && sameScale(call.getArgument(0), other.getArgument(0), origins))
                .filter(other -> !mode.equals(FinanceFacts.rounding(other)) && differentResults(call, other))
                .findFirst().ifPresent(first -> scan.report(call, "Сверьте " + FinanceFacts.rounding(first) + " и " + mode));
    }

    private static boolean rounded(MethodCallExpr call) {
        return call.getArguments().size() == 2 && FinanceFacts.decimal(call) && !FinanceFacts.rounding(call).isEmpty()
                && reachable(call);
    }

    private static boolean differentResults(MethodCallExpr call, MethodCallExpr other) {
        BigDecimal first = DecimalValues.amount(call);
        BigDecimal second = DecimalValues.amount(other);
        return first == null || second == null || first.compareTo(second) != 0;
    }

    private static boolean sameScale(Expression first, Expression second, ValueOrigins values) {
        Integer scale = DecimalValues.scale(first);
        return scale == null ? values.same(first, second) : scale.equals(DecimalValues.scale(second));
    }

    public static void percentage(Review scan) {
        scan.calls("multiply").filter(call -> call.getArguments().size() == 1 && call.getScope().isPresent())
                .forEach(call -> {
                    Expression left = call.getScope().orElseThrow();
                    Expression right = call.getArgument(0);
                    Expression rate = percentage(left) ? left : percentage(right) ? right : null;
                    if (rate == null || !FinanceFacts.decimal(call) || !reachable(call)) {
                        return;
                    }
                    Expression base = DecimalValues.source(rate == left ? right : left);
                    if (base instanceof MethodCallExpr source && conversion(source)) {
                        return;
                    }
                    List<MethodCallExpr> next = uses(call);
                    if (next.isEmpty() || !next.stream().allMatch(MonetaryCalculations::conversion)) {
                        scan.report(call, "Проверьте единицы " + rate + " и перевод процентов в долю");
                    }
                });
    }

    private static boolean percentage(Expression value) {
        if (!value.isNameExpr() && !value.isFieldAccessExpr()
                || !PERCENT.matcher(value.isNameExpr() ? value.asNameExpr().getNameAsString()
                        : value.asFieldAccessExpr().getNameAsString()).matches()) {
            return false;
        }
        BigDecimal rate = DecimalValues.amount(value);
        return rate != null && rate.compareTo(BigDecimal.ONE) > 0 && rate.compareTo(HUNDRED) <= 0;
    }

    private static boolean conversion(MethodCallExpr call) {
        if (call.getArguments().isEmpty()) {
            return false;
        }
        Expression first = call.getArgument(0);
        return switch (call.getNameAsString()) {
            case "scaleByPowerOfTen" -> ValueOrigins.number(first) == -2;
            case "movePointLeft" -> ValueOrigins.number(first) == 2;
            case "divide" -> equal(DecimalValues.amount(first), HUNDRED);
            case "multiply" -> equal(DecimalValues.amount(first), BigDecimal.valueOf(1, 2));
            default -> false;
        };
    }

    private static boolean equal(BigDecimal value, BigDecimal expected) {
        return value != null && value.compareTo(expected) == 0;
    }

    private static boolean reachable(Node call) {
        return Nodes.enclosingCallable(call).filter(owner -> ConstantValues.isUnreachable(call, owner)).isEmpty();
    }

    /** Только потребители именно этого результата. Деление где-то в том же методе не нормализует процент. */
    private static List<MethodCallExpr> uses(MethodCallExpr source) {
        Node parent = ValueOrigins.parent(source);
        if (parent instanceof MethodCallExpr direct && direct.getScope().map(Nodes::unwrap).orElse(null) == source) {
            return List.of(direct);
        }
        if (!(parent instanceof VariableDeclarator variable) || ConstantValues.isReassigned(variable)) {
            return List.of();
        }
        MethodDeclaration owner = Evidence.method(source).orElse(null);
        if (owner == null) {
            return List.of();
        }
        List<MethodCallExpr> uses = new ArrayList<>();
        for (NameExpr use : owner.findAll(NameExpr.class)) {
            if (use.getNameAsString().equals(variable.getNameAsString()) && Evidence.before(source, use)
                    && LocalTypes.findDeclaration(use).orElse(null) == variable && reachable(use)
                    && ValueOrigins.parent(use) instanceof MethodCallExpr call
                    && call.getScope().map(Nodes::unwrap).orElse(null) == use) {
                uses.add(call);
            }
        }
        return uses;
    }
}

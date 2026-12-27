package ru.akvine.zond.rules.support.money;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Set;

/** Ограниченный разбор выражений над неизменяемыми BigDecimal без загрузки кода проекта. */
public final class DecimalValues {
    public static final String TYPE = "java.math.BigDecimal";
    private static final String NAME = "BigDecimal";
    private static final int LIMIT = 128;
    private static final Set<String> PRODUCERS = Set.of("add", "subtract", "multiply", "divide", "divideToIntegralValue",
            "remainder", "stripTrailingZeros", "scaleByPowerOfTen", "movePointLeft", "movePointRight", "setScale",
            "min", "max", "negate", "abs", "round", "plus", "pow", "sqrt", "ulp");
    private static final Set<String> ROUNDINGS = Set.of("UP", "DOWN", "CEILING", "FLOOR", "HALF_UP",
            "HALF_DOWN", "HALF_EVEN", "UNNECESSARY");

    private DecimalValues() {
    }

    public static boolean decimal(Expression input) {
        Expression value = Nodes.unwrap(input);
        for (int step = 0; step < 8; step++) {
            if (value instanceof ObjectCreationExpr object) {
                return construction(object);
            }
            if (value instanceof MethodCallExpr call) {
                if (Evidence.named(call, "valueOf") && LibrarySymbols.on(call, TYPE)) {
                    return true;
                }
                if (call.getScope().isPresent() && PRODUCERS.contains(call.getNameAsString())) {
                    value = Nodes.unwrap(call.getScope().orElseThrow());
                    continue;
                }
            }
            if (LocalTypes.typeOf(value).filter(NAME::equals).isPresent()) {
                return LibraryTypes.compatible(value, NAME, TYPE);
            }
            return constant(value) != null;
        }
        return false;
    }

    public static boolean construction(ObjectCreationExpr creation) {
        return NAME.equals(creation.getType().getNameAsString()) && LibraryTypes.compatible(creation, NAME, TYPE);
    }

    public static Expression source(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        if ((value.isNameExpr() || value.isFieldAccessExpr())
                && LocalTypes.findDeclaration(value).orElse(null) instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof FieldDeclaration field
                && field.isFinal() && variable.getInitializer().isPresent() && !ConstantValues.isReassigned(variable)) {
            return LocalTypes.initialExpression(variable.getInitializer().orElseThrow());
        }
        return value;
    }

    public static BigDecimal amount(Expression input) {
        if (input == null) {
            return null;
        }
        try {
            return evaluate(input, 8);
        } catch (ArithmeticException | NumberFormatException unavailable) {
            return null;
        }
    }

    private static BigDecimal evaluate(Expression input, int depth) {
        if (depth <= 0) {
            return null;
        }
        Expression value = source(input);
        if (value instanceof MethodCallExpr call) {
            if (Evidence.named(call, "valueOf") && LibrarySymbols.on(call, TYPE)) {
                return factory(call);
            }
            if (call.getScope().isEmpty() || !PRODUCERS.contains(call.getNameAsString())) {
                return null;
            }
            BigDecimal left = evaluate(call.getScope().orElseThrow(), depth - 1);
            return left == null ? null : bounded(operation(call, left, depth - 1));
        }
        if (value instanceof ObjectCreationExpr creation && creation.getArguments().size() == 1 && construction(creation)) {
            Object arg = primitive(creation.getArgument(0));
            if (arg instanceof String literal && literal.length() <= LIMIT) {
                return bounded(new BigDecimal(literal));
            }
            if (arg instanceof Long integer) {
                return BigDecimal.valueOf(integer);
            }
            if (arg instanceof Double binary && Double.isFinite(binary)) {
                // zond:ignore jr:26
                return bounded(new BigDecimal(binary));
            }
        }
        return constant(value);
    }

    public static Object primitive(Expression input) {
        Object value = ConstantValues.evaluate(input).orElse(null);
        if (value == null) {
            Expression initial = source(input);
            if (initial != input) {
                value = ConstantValues.evaluate(initial).orElse(null);
            }
        }
        return value;
    }

    private static BigDecimal constant(Expression value) {
        if (!(value.isNameExpr() || value.isFieldAccessExpr())) {
            return null;
        }
        BigDecimal number = switch (LibrarySymbols.constantName(value)) {
            case "ZERO" -> BigDecimal.ZERO;
            case "ONE" -> BigDecimal.ONE;
            case "TWO" -> BigDecimal.valueOf(2);
            case "TEN" -> BigDecimal.TEN;
            default -> null;
        };
        return number != null && LibrarySymbols.constantOwner(value, TYPE) ? number : null;
    }

    private static BigDecimal factory(MethodCallExpr call) {
        if (call.getArguments().isEmpty()) {
            return null;
        }
        Object value = primitive(call.getArgument(0));
        if (call.getArguments().size() == 1) {
            if (value instanceof Long integer) {
                return BigDecimal.valueOf(integer);
            }
            if (value instanceof Double decimal && Double.isFinite(decimal)) {
                return bounded(BigDecimal.valueOf(decimal));
            }
        }
        if (call.getArguments().size() == 2 && value instanceof Long integer) {
            Integer places = scale(call.getArgument(1));
            if (places != null) {
                return BigDecimal.valueOf(integer, places);
            }
        }
        return null;
    }

    private static BigDecimal operation(MethodCallExpr call, BigDecimal left, int depth) {
        int count = call.getArguments().size();
        if (count == 0) {
            return switch (call.getNameAsString()) {
                case "stripTrailingZeros" -> left.stripTrailingZeros();
                case "abs" -> left.abs();
                case "negate" -> left.negate();
                case "plus" -> left;
                default -> null;
            };
        }
        Expression first = call.getArgument(0);
        if (Evidence.named(call, "setScale", "movePointLeft", "movePointRight", "scaleByPowerOfTen")) {
            Integer places = scale(first);
            if (places == null) {
                return null;
            }
            if (count == 2 && Evidence.named(call, "setScale")) {
                RoundingMode rounding = rounding(call.getArgument(1));
                return rounding == null ? null : left.setScale(places, rounding);
            }
            if (count != 1) {
                return null;
            }
            return switch (call.getNameAsString()) {
                case "setScale" -> left.setScale(places);
                case "movePointLeft" -> left.movePointLeft(places);
                case "movePointRight" -> left.movePointRight(places);
                default -> left.scaleByPowerOfTen(places);
            };
        }
        if (!Evidence.named(call, "add", "subtract", "multiply", "divide", "min", "max")) {
            return null;
        }
        BigDecimal right = evaluate(first, depth);
        if (right == null) {
            return null;
        }
        if (Evidence.named(call, "divide")) {
            return divide(call, left, right);
        }
        if (count != 1) {
            return null;
        }
        return switch (call.getNameAsString()) {
            case "add" -> left.add(right);
            case "subtract" -> left.subtract(right);
            case "multiply" -> left.multiply(right);
            case "max" -> left.max(right);
            default -> left.min(right);
        };
    }

    public static BigDecimal divide(MethodCallExpr call, BigDecimal left, BigDecimal right) {
        int count = call.getArguments().size();
        if (count == 1) {
            return left.divide(right);
        }
        if (count == 2) {
            RoundingMode rounding = rounding(call.getArgument(1));
            if (rounding != null) {
                return left.divide(right, rounding);
            }
            MathContext context = context(call.getArgument(1));
            return context == null ? null : left.divide(right, context);
        }
        if (count == 3) {
            RoundingMode rounding = rounding(call.getArgument(2));
            Integer places = scale(call.getArgument(1));
            return rounding == null || places == null ? null : left.divide(right, places, rounding);
        }
        return null;
    }

    public static Integer scale(Expression expression) {
        Object value = primitive(expression);
        return value instanceof Long number && number >= -LIMIT && number <= LIMIT ? number.intValue() : null;
    }

    private static BigDecimal bounded(BigDecimal value) {
        // До любой операции с выравниванием масштабов. Короткая строка "1E+999999999" тоже опасна.
        return value != null && value.scale() >= -LIMIT && value.scale() <= LIMIT && value.precision() <= LIMIT
                ? value : null;
    }

    public static RoundingMode rounding(Expression input) {
        Expression value = source(input);
        String name = LibrarySymbols.constantName(value);
        return ROUNDINGS.contains(name) && LibrarySymbols.constantOwner(value, "java.math.RoundingMode")
                ? RoundingMode.valueOf(name) : null;
    }

    public static MathContext context(Expression input) {
        Expression value = source(input);
        if (value instanceof ObjectCreationExpr creation && creation.getType().getNameAsString().equals("MathContext")
                && LibraryTypes.compatible(value, "MathContext", "java.math.MathContext")
                && !creation.getArguments().isEmpty()) {
            Integer digits = scale(creation.getArgument(0));
            if (digits == null || digits < 0) {
                return null;
            }
            if (creation.getArguments().size() == 1) {
                return new MathContext(digits);
            }
            RoundingMode rounding = rounding(creation.getArgument(1));
            return rounding == null ? null : new MathContext(digits, rounding);
        }
        if (!LibrarySymbols.constantOwner(value, "java.math.MathContext")) {
            return null;
        }
        return switch (LibrarySymbols.constantName(value)) {
            case "DECIMAL32" -> MathContext.DECIMAL32;
            case "DECIMAL64" -> MathContext.DECIMAL64;
            case "DECIMAL128" -> MathContext.DECIMAL128;
            case "UNLIMITED" -> MathContext.UNLIMITED;
            default -> null;
        };
    }
}

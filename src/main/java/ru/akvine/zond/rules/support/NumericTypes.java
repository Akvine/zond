package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;

import java.util.Optional;
import java.util.Set;

/** Тип операции вычисляется до приведения к типу результата, включая распаковку классов-обёрток. */
public final class NumericTypes {
    private static final Set<String> INTEGRAL = Set.of("int", "long");

    private NumericTypes() {
    }

    public static Optional<String> promoted(Expression operand) {
        return LocalTypes.typeOf(operand).flatMap(type -> switch (type) {
            case "byte", "Byte", "short", "Short", "char", "Character", "int", "Integer" -> Optional.of("int");
            case "long", "Long" -> Optional.of("long");
            case "float", "Float" -> Optional.of("float");
            case "double", "Double" -> Optional.of("double");
            default -> Optional.empty();
        });
    }

    public static Optional<String> promoted(Expression left, Expression right) {
        return promoted(left).flatMap(a -> promoted(right).map(b -> wider(a, b)));
    }

    public static String wider(String left, String right) {
        if (left.equals("double") || right.equals("double")) {
            return "double";
        }
        if (left.equals("float") || right.equals("float")) {
            return "float";
        }
        if (left.equals("long") || right.equals("long")) {
            return "long";
        }
        return "int";
    }

    public static Optional<String> resultType(Expression expression) {
        if (expression instanceof BinaryExpr binary) {
            return switch (binary.getOperator()) {
                case PLUS, MINUS, MULTIPLY, DIVIDE, REMAINDER -> promoted(binary.getLeft(), binary.getRight());
                case BINARY_AND, BINARY_OR, XOR -> promoted(binary.getLeft(), binary.getRight())
                        .filter(INTEGRAL::contains);
                case LEFT_SHIFT, SIGNED_RIGHT_SHIFT, UNSIGNED_RIGHT_SHIFT ->
                        promoted(binary.getLeft()).filter(INTEGRAL::contains);
                default -> Optional.empty();
            };
        }
        if (expression instanceof UnaryExpr unary) {
            return switch (unary.getOperator()) {
                case PLUS, MINUS, BITWISE_COMPLEMENT -> promoted(unary.getExpression());
                default -> Optional.empty();
            };
        }
        if (expression.isFieldAccessExpr() && expression.asFieldAccessExpr().getNameAsString().equals("length")) {
            return LocalTypes.typeOf(expression.asFieldAccessExpr().getScope())
                    .filter(type -> type.endsWith("[]")).map(type -> "int");
        }
        return Optional.empty();
    }

    public static boolean losesFraction(BinaryExpr division) {
        if (division.getOperator() != BinaryExpr.Operator.DIVIDE
                || promoted(division.getLeft(), division.getRight()).filter(INTEGRAL::contains).isEmpty()) {
            return false;
        }
        Expression divisor = Nodes.unwrap(division.getRight());
        Optional<Long> denominator = integerConstant(divisor);
        Optional<Long> numerator = integerConstant(division.getLeft());
        if (numerator.filter(value -> value == 0).isPresent()) {
            return false;
        }
        if (denominator.isEmpty()) {
            return true;
        }
        long value = denominator.get();
        return value != 0 && value != 1 && value != -1 && numerator.map(n -> n % value != 0).orElse(true);
    }

    /** Аргумент int без усечения неподходящей длинной константы. */
    public static Optional<Integer> intConstant(Expression value) {
        return integerConstant(value).filter(number -> number >= Integer.MIN_VALUE && number <= Integer.MAX_VALUE)
                .map(Long::intValue);
    }

    public static Optional<Long> integerConstant(Expression value) {
        return ConstantValues.evaluate(value).filter(Long.class::isInstance).map(Long.class::cast);
    }
}

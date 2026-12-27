package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;

import java.util.List;
import java.util.Optional;

/** Вычисляет выражения в Java-типах. Значение параметра действует только в рамках одного вызова. */
public final class ConstantEvaluator {
    private static final int MAX_DEPTH = 8;
    private static final ConstantEvaluator UNBOUND = new ConstantEvaluator(null, null);
    private final Parameter parameter;
    private final Object argument;

    private ConstantEvaluator(Parameter parameter, Object argument) {
        this.parameter = parameter;
        this.argument = argument;
    }

    public static ConstantEvaluator unbound() {
        return UNBOUND;
    }

    public static ConstantEvaluator indexed(Parameter parameter, int index) {
        return new ConstantEvaluator(parameter, index);
    }

    public static Optional<ConstantEvaluator> forArgument(Parameter parameter, Expression expression) {
        return UNBOUND.value(expression).map(value -> new ConstantEvaluator(parameter, value));
    }

    public Optional<Object> value(Expression expression) {
        return evaluate(expression, 0);
    }

    public Optional<Boolean> condition(Expression expression) {
        return value(expression).filter(Boolean.class::isInstance).map(Boolean.class::cast);
    }

    private Optional<Object> evaluate(Expression expression, int depth) {
        if (depth > MAX_DEPTH) {
            return Optional.empty();
        }
        Expression value = Nodes.unwrap(expression);
        try {
            if (value.isIntegerLiteralExpr()) {
                return Optional.of(value.asIntegerLiteralExpr().asNumber().intValue());
            }
            if (value.isLongLiteralExpr()) {
                return Optional.of(value.asLongLiteralExpr().asNumber().longValue());
            }
            if (value.isDoubleLiteralExpr()) {
                String literal = value.asDoubleLiteralExpr().getValue();
                if (literal.endsWith("f") || literal.endsWith("F")) {
                    return Optional.of(Float.parseFloat(literal.replace("_", "")));
                }
                return Optional.of(value.asDoubleLiteralExpr().asDouble());
            }
        } catch (NumberFormatException exception) {
            return Optional.empty();
        }
        if (value.isCharLiteralExpr()) {
            return Optional.of(value.asCharLiteralExpr().asChar());
        }
        if (value.isCastExpr() && value.asCastExpr().getType().isPrimitiveType()) {
            String type = value.asCastExpr().getType().asPrimitiveType().getType().asString();
            return evaluate(value.asCastExpr().getExpression(), depth + 1)
                    .filter(known -> known instanceof Boolean && type.equals("boolean")
                            || ConstantArithmetic.numeric(known) && !type.equals("boolean"))
                    .map(known -> ConstantArithmetic.convert(type, known));
        }
        if (value.isBooleanLiteralExpr()) {
            return Optional.of(value.asBooleanLiteralExpr().getValue());
        }
        if (value.isStringLiteralExpr()) {
            return Optional.of(value.asStringLiteralExpr().asString());
        }
        if (value.isUnaryExpr()) {
            return unary(value.asUnaryExpr(), depth);
        }
        if (value.isBinaryExpr()) {
            return binary(value.asBinaryExpr(), depth);
        }
        if (value.isConditionalExpr()) {
            ConditionalExpr branch = value.asConditionalExpr();
            return evaluate(branch.getCondition(), depth + 1)
                    .filter(Boolean.class::isInstance)
                    .flatMap(known -> selectedValue(branch, (Boolean) known, depth));
        }
        if (value.isNameExpr() || value.isFieldAccessExpr()) {
            return variable(value, depth);
        }
        if (value.isMethodCallExpr()) {
            return stringMethod(value.asMethodCallExpr(), depth);
        }
        return Optional.empty();
    }

    private Optional<Object> selectedValue(ConditionalExpr branch, boolean thenSelected, int depth) {
        Expression selected = thenSelected ? branch.getThenExpr() : branch.getElseExpr();
        Expression other = thenSelected ? branch.getElseExpr() : branch.getThenExpr();
        Optional<Object> known = evaluate(selected, depth + 1);
        if (known.isEmpty() || !ConstantArithmetic.numeric(known.get())) {
            return known;
        }
        // Условное выражение может расширять результат даже при известном условии.
        Optional<String> type = NumericTypes.promoted(selected, other);
        if (type.isEmpty()) {
            return known;
        }
        if (type.get().equals("int") && charResult(selected, other, depth)) {
            return known.map(value -> ConstantArithmetic.convert("char", value));
        }
        return known.map(value -> ConstantArithmetic.convert(type.get(), value));
    }

    // В паре char и int типом всего выражения остаётся char, только если int —
    // константа времени компиляции и представима без потерь.
    private boolean charResult(Expression selected, Expression other, int depth) {
        String first = LocalTypes.typeOf(selected).orElse("");
        String second = LocalTypes.typeOf(other).orElse("");
        if (first.equals("char") && second.equals("char")) {
            return true;
        }
        Expression integer;
        if (first.equals("char") && second.equals("int")) {
            integer = other;
        } else if (first.equals("int") && second.equals("char")) {
            integer = selected;
        } else {
            return false;
        }
        if (!Nodes.unwrap(integer).isIntegerLiteralExpr()) {
            return false;
        }
        return evaluate(integer, depth + 1).filter(value -> value instanceof Integer n
                && n >= Character.MIN_VALUE && n <= Character.MAX_VALUE).isPresent();
    }

    private Optional<Object> unary(UnaryExpr unary, int depth) {
        Optional<Object> operand = evaluate(unary.getExpression(), depth + 1);
        if (unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return operand.filter(Boolean.class::isInstance).map(value -> !(Boolean) value);
        }
        return operand.flatMap(value -> ConstantArithmetic.unary(unary.getOperator(), value));
    }

    private Optional<Object> binary(BinaryExpr binary, int depth) {
        Optional<Object> left = evaluate(binary.getLeft(), depth + 1);
        // false && x и true || x известны и без правой части
        if (binary.getOperator() == BinaryExpr.Operator.AND && left.filter(Boolean.FALSE::equals).isPresent()
                || binary.getOperator() == BinaryExpr.Operator.OR && left.filter(Boolean.TRUE::equals).isPresent()) {
            return left;
        }
        Optional<Object> right = evaluate(binary.getRight(), depth + 1);
        if (left.isEmpty() || right.isEmpty()) {
            return Optional.empty();
        }
        Object a = left.get();
        Object b = right.get();
        if (binary.getOperator() == BinaryExpr.Operator.PLUS && (a instanceof String || b instanceof String)) {
            return Optional.of(String.valueOf(a) + b);
        }
        if ((binary.getOperator() == BinaryExpr.Operator.EQUALS
                || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS)
                && referenceOperand(binary.getLeft()) && referenceOperand(binary.getRight())) {
            // Для двух ссылок == проверяет идентичность объектов, в том числе у классов-обёрток.
            return Optional.empty();
        }
        if (a instanceof Boolean first && b instanceof Boolean second) {
            return switch (binary.getOperator()) {
                case AND, BINARY_AND -> Optional.of(first && second);
                case OR, BINARY_OR -> Optional.of(first || second);
                case XOR -> Optional.of(first ^ second);
                case EQUALS -> Optional.of(first.equals(second));
                case NOT_EQUALS -> Optional.of(!first.equals(second));
                default -> Optional.empty();
            };
        }
        return ConstantArithmetic.binary(binary.getOperator(), a, b);
    }

    private boolean referenceOperand(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value.isNameExpr() || value.isFieldAccessExpr()) {
            return ConstantDeclarations.variable(value).map(variable -> !variable.getType().isPrimitiveType())
                    .orElseGet(() -> value.isNameExpr() || JdkConstants.read(value.asFieldAccessExpr()).isEmpty());
        }
        if (value.isConditionalExpr()) {
            return LocalTypes.typeOf(value).map(type -> !isPrimitive(type)).orElse(true);
        }
        return value.isStringLiteralExpr();
    }

    private boolean isPrimitive(String type) {
        return switch (type) {
            case "boolean", "byte", "short", "int", "long", "char", "float", "double" -> true;
            default -> false;
        };
    }

    private Optional<Object> variable(Expression name, int depth) {
        if (parameter != null && name.isNameExpr()
                && name.asNameExpr().getNameAsString().equals(parameter.getNameAsString())
                && LocalTypes.findDeclaration(name).orElse(null) == parameter) {
            return Optional.of(argument);
        }
        VariableDeclarator variable = ConstantDeclarations.variable(name).orElse(null);
        if (variable == null) {
            return name.isFieldAccessExpr() ? JdkConstants.read(name.asFieldAccessExpr()) : Optional.empty();
        }
        if (variable.getInitializer().isEmpty() || !ConstantDeclarations.stable(variable)) {
            return Optional.empty();
        }
        Optional<Object> initial = evaluate(variable.getInitializer().get(), depth + 1);
        if (variable.getType().isPrimitiveType()) {
            String type = variable.getType().asPrimitiveType().getType().asString();
            return initial.map(value -> ConstantArithmetic.convert(type, value));
        }
        return initial;
    }

    // "ABC".charAt(1), guess.length(), mode.equals("safe")
    private Optional<Object> stringMethod(MethodCallExpr call, int depth) {
        Optional<Object> scope = call.getScope().flatMap(found -> evaluate(found, depth + 1));
        if (scope.isEmpty() || !(scope.get() instanceof String text)) {
            return Optional.empty();
        }
        List<Optional<Object>> arguments = call.getArguments().stream()
                .map(argument -> evaluate(argument, depth + 1))
                .toList();
        if (arguments.stream().anyMatch(Optional::isEmpty)) {
            return Optional.empty();
        }
        String method = call.getNameAsString();
        if (arguments.isEmpty()) {
            return switch (method) {
                case "length" -> Optional.of(text.length());
                case "isBlank" -> Optional.of(text.isBlank());
                case "isEmpty" -> Optional.of(text.isEmpty());
                default -> Optional.empty();
            };
        }
        Object argument = arguments.get(0).get();
        if (arguments.size() == 1 && "charAt".equals(method) && argument instanceof Integer index
                && index >= 0 && index < text.length()) {
            return Optional.of(text.charAt(index));
        }
        if (arguments.size() == 1 && "equals".equals(method)) {
            return Optional.of(text.equals(argument));
        }
        return Optional.empty();
    }
}

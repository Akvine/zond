package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;

import java.util.Set;
import java.util.function.Predicate;

/** Когда операция над заполненным java.util.Optional гарантирует наличие результата. */
public final class OptionalTransform {
    private static final Set<String> STRING_METHODS = Set.of("strip", "trim", "stripLeading", "stripTrailing", "length",
            "isBlank", "isEmpty", "toUpperCase", "toLowerCase", "toString", "hashCode", "chars", "lines", "getBytes");

    private OptionalTransform() {
    }

    public static boolean preserves(MethodCallExpr operator, Expression argument) {
        String method = operator.getNameAsString();
        if (argument instanceof MethodReferenceExpr reference) {
            String name = reference.getIdentifier();
            return switch (method) {
                case "map" -> owner(reference, "java.lang.String") && STRING_METHODS.contains(name);
                case "flatMap" -> owner(reference, "java.util.Optional") && (name.equals("of") || name.equals("ofNullable"));
                case "filter" -> name.equals("nonNull") && owner(reference, "java.util.Objects");
                default -> false;
            };
        }
        if (!(argument instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1
                || ConstantValues.isReassigned(lambda.getParameter(0))) {
            return false;
        }
        Parameter parameter = lambda.getParameter(0);
        Expression result = result(lambda);
        if (result == null) {
            return false;
        }
        return switch (method) {
            case "filter" -> result.isBooleanLiteralExpr() && result.asBooleanLiteralExpr().getValue()
                    || nonNull(result, true, value -> parameter(value, parameter));
            case "map" -> parameter(result, parameter) || OptionalPresence.notNull(result)
                    || result instanceof MethodCallExpr call && STRING_METHODS.contains(call.getNameAsString())
                    && call.getArguments().isEmpty() && call.getScope().filter(scope -> parameter(scope, parameter)).isPresent()
                    && stringReceiver(operator);
            case "flatMap" -> result instanceof MethodCallExpr call && call.getArguments().size() == 1
                    && LibrarySymbols.on(call, "java.util.Optional") && (call.getNameAsString().equals("of")
                    || call.getNameAsString().equals("ofNullable") && (parameter(call.getArgument(0), parameter)
                    || OptionalPresence.notNull(call.getArgument(0))));
            default -> false;
        };
    }

    public static Expression result(LambdaExpr lambda) {
        if (lambda.getBody() instanceof BlockStmt block && block.getStatements().size() == 1
                && block.getStatement(0) instanceof ReturnStmt result) {
            return result.getExpression().map(Nodes::unwrap).orElse(null);
        }
        return lambda.getExpressionBody().map(Nodes::unwrap).orElse(null);
    }

    public static boolean stringReceiver(MethodCallExpr operation) {
        Expression receiver = operation.getScope().orElse(null);
        if (receiver == null) {
            return false;
        }
        if (LibraryTypes.declared(receiver).flatMap(type -> LibraryTypes.argument(type, 0))
                .filter(type -> LibraryTypes.isType(type, "java.lang.String")).isPresent()) {
            return true;
        }
        return receiver instanceof MethodCallExpr factory && factory.getArguments().size() == 1
                && factory.getNameAsString().equals("of") && LibrarySymbols.on(factory, "java.util.Optional")
                && LocalTypes.typeOf(factory.getArgument(0)).filter("String"::equals).isPresent();
    }

    public static boolean owner(MethodReferenceExpr reference, String qualified) {
        String name = qualified.substring(qualified.lastIndexOf('.') + 1);
        String written = reference.getScope().toString();
        return qualified.equals(written) || name.equals(written)
                && LibraryTypes.imported(reference, qualified, name);
    }

    public static boolean parameter(Expression value, Parameter parameter) {
        return Nodes.unwrap(value) instanceof NameExpr name && LocalTypes.findDeclaration(name).orElse(null) == parameter;
    }

    public static boolean guarded(Expression value) {
        if (!(value instanceof NameExpr use)) {
            return false;
        }
        return Guards.guardedByBranch(use, (test, truth) -> nonNull(test, truth, operand ->
                operand instanceof NameExpr checked && AssertedValues.sameValue(checked, use)));
    }

    public static boolean nonNull(Expression test, boolean truth, Predicate<Expression> refers) {
        if (test instanceof BinaryExpr comparison) {
            BinaryExpr.Operator required = truth ? BinaryExpr.Operator.NOT_EQUALS : BinaryExpr.Operator.EQUALS;
            if (comparison.getOperator() != required) {
                return false;
            }
            Expression left = Nodes.unwrap(comparison.getLeft());
            Expression right = Nodes.unwrap(comparison.getRight());
            return left.isNullLiteralExpr() && refers.test(right) || right.isNullLiteralExpr() && refers.test(left);
        }
        return test instanceof MethodCallExpr call && call.getArguments().size() == 1
                && call.getNameAsString().equals(truth ? "nonNull" : "isNull")
                && LibrarySymbols.qualified(call, "java.util.Objects") && refers.test(Nodes.unwrap(call.getArgument(0)));
    }
}

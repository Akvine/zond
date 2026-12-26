package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;

import java.util.Optional;
import java.util.function.Predicate;

/** Отбирает методы по условиям, смысл которых известен именно для java.lang.reflect.Method. */
public final class ReflectiveMethodFilter {
    private final String variable;

    public ReflectiveMethodFilter(String variable) {
        this.variable = variable;
    }

    public static Optional<Predicate<MethodDeclaration>> lambda(Expression expression) {
        if (Nodes.unwrap(expression) instanceof LambdaExpr lambda && lambda.getParameters().size() == 1) {
            return lambda.getExpressionBody()
                    .flatMap(new ReflectiveMethodFilter(lambda.getParameter(0).getNameAsString())::parse);
        }
        return Optional.empty();
    }

    public Optional<Predicate<MethodDeclaration>> parse(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return parse(unary.getExpression()).map(Predicate::negate);
        }
        if (value instanceof BinaryExpr binary) {
            return binary(binary);
        }
        if (!(value instanceof MethodCallExpr call) || call.getArguments().size() != 1) {
            return Optional.empty();
        }
        Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
        Expression argument = Nodes.unwrap(call.getArgument(0));
        if (reads(argument, "getModifiers") && (scope == null || scope.toString().equals("Modifier")
                || scope.toString().equals("java.lang.reflect.Modifier"))) {
            return switch (call.getNameAsString()) {
                case "isPublic" -> Optional.of(MethodDeclaration::isPublic);
                case "isProtected" -> Optional.of(MethodDeclaration::isProtected);
                case "isPrivate" -> Optional.of(MethodDeclaration::isPrivate);
                case "isStatic" -> Optional.of(MethodDeclaration::isStatic);
                case "isAbstract" -> Optional.of(MethodDeclaration::isAbstract);
                default -> Optional.empty();
            };
        }
        if (refersToMethod(scope) && call.getNameAsString().equals("isAnnotationPresent")
                && argument instanceof ClassExpr annotation) {
            return Optional.of(method -> Annotations.has(method, LocalTypes.typeName(annotation.getType())));
        }
        if (reads(scope, "getName")) {
            return text(argument).flatMap(name -> nameTest(call.getNameAsString(), name));
        }
        if (scope != null && reads(argument, "getName") && call.getNameAsString().equals("equals")) {
            return text(scope).map(name -> method -> name.equals(method.getNameAsString()));
        }
        return Optional.empty();
    }

    private Optional<Predicate<MethodDeclaration>> binary(BinaryExpr expression) {
        BinaryExpr.Operator operator = expression.getOperator();
        Expression left = Nodes.unwrap(expression.getLeft());
        Expression right = Nodes.unwrap(expression.getRight());
        if (operator == BinaryExpr.Operator.AND || operator == BinaryExpr.Operator.OR) {
            return parse(left).flatMap(first -> parse(right).map(second ->
                    operator == BinaryExpr.Operator.AND ? first.and(second) : first.or(second)));
        }
        if (operator != BinaryExpr.Operator.EQUALS && operator != BinaryExpr.Operator.NOT_EQUALS) {
            return Optional.empty();
        }
        Expression count;
        if (reads(left, "getParameterCount")) {
            count = right;
        } else if (reads(right, "getParameterCount")) {
            count = left;
        } else {
            return Optional.empty();
        }
        return ConstantValues.evaluate(count).filter(Long.class::isInstance)
                .map(Long.class::cast).map(expected -> method ->
                        (method.getParameters().size() == expected) == (operator == BinaryExpr.Operator.EQUALS));
    }

    private Optional<Predicate<MethodDeclaration>> nameTest(String operation, String name) {
        return switch (operation) {
            case "equals" -> Optional.of(method -> method.getNameAsString().equals(name));
            case "startsWith" -> Optional.of(method -> method.getNameAsString().startsWith(name));
            case "endsWith" -> Optional.of(method -> method.getNameAsString().endsWith(name));
            default -> Optional.empty();
        };
    }

    private Optional<String> text(Expression expression) {
        return ConstantValues.evaluate(expression).filter(String.class::isInstance).map(String.class::cast);
    }

    public boolean reads(Expression expression, String property) {
        return expression instanceof MethodCallExpr call && call.getNameAsString().equals(property)
                && call.getArguments().isEmpty() && call.getScope().map(this::refersToMethod).orElse(false);
    }

    public boolean refersToMethod(Expression expression) {
        return expression != null && Nodes.unwrap(expression).isNameExpr()
                && Nodes.unwrap(expression).asNameExpr().getNameAsString().equals(variable);
    }
}

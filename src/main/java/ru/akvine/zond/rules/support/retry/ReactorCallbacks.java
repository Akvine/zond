package ru.akvine.zond.rules.support.retry;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TaskInterleavings;

import java.util.Set;

/** Выделяет обработчики, которые завершают ошибку без запуска новой работы. */
public final class ReactorCallbacks {
    private static final Set<String> SIMPLE_FALLBACK = Set.of("just", "empty", "justOrEmpty");

    private ReactorCallbacks() {
    }

    public static boolean recovered(MethodCallExpr stage) {
        if (!Evidence.named(stage, "onErrorComplete", "onErrorReturn", "onErrorResume")) {
            return false;
        }
        int expected = Evidence.named(stage, "onErrorComplete") ? 0 : 1;
        if (stage.getArguments().size() != expected) {
            if (stage.getArguments().size() != expected + 1 || !allErrors(stage.getArgument(0))) {
                return false;
            }
        }
        if (!Evidence.named(stage, "onErrorResume")) {
            return true;
        }
        Expression callback = Nodes.unwrap(stage.getArguments().getLast().orElseThrow());
        if (!(callback instanceof LambdaExpr lambda)) {
            return false;
        }
        return body(lambda) instanceof MethodCallExpr fallback && safeResult(fallback);
    }

    private static boolean allErrors(Expression argument) {
        Expression predicate = Nodes.unwrap(argument);
        if (predicate instanceof ClassExpr literal) {
            return LibraryTypes.isType(literal.getType(), "java.lang.Throwable");
        }
        return predicate instanceof LambdaExpr lambda && body(lambda) instanceof BooleanLiteralExpr literal
                && literal.getValue();
    }

    public static Expression body(LambdaExpr lambda) {
        if (lambda.getBody().isBlockStmt() && lambda.getBody().asBlockStmt().getStatements().size() != 1) {
            return null;
        }
        return TaskInterleavings.composedStage(lambda).map(Nodes::unwrap).orElse(null);
    }

    private static boolean safeResult(MethodCallExpr factory) {
        return SIMPLE_FALLBACK.contains(factory.getNameAsString()) && ReactorSources.publisherFactory(factory)
                && factory.getArguments().stream().allMatch(argument -> safeValue(Nodes.unwrap(argument), null));
    }

    public static boolean transparent(MethodCallExpr stage) {
        if (stage.getArguments().size() != 1) {
            return false;
        }
        Expression argument = Nodes.unwrap(stage.getArgument(0));
        if (Evidence.named(stage, "switchIfEmpty")) {
            return argument instanceof MethodCallExpr factory && safeResult(factory);
        }
        if (Evidence.named(stage, "flatMap", "flatMapMany")) {
            return reference(argument, "just");
        }
        if (!Evidence.named(stage, "map") || !(argument instanceof LambdaExpr lambda)
                || lambda.getParameters().size() != 1) {
            return false;
        }
        String parameter = lambda.getParameter(0).getNameAsString();
        Expression result = body(lambda);
        if (result instanceof BinaryExpr binary) {
            return switch (binary.getOperator()) {
                case PLUS, MINUS, MULTIPLY, BINARY_AND, BINARY_OR, XOR, LEFT_SHIFT, SIGNED_RIGHT_SHIFT,
                        UNSIGNED_RIGHT_SHIFT -> safeValue(Nodes.unwrap(binary.getLeft()), parameter)
                        && safeValue(Nodes.unwrap(binary.getRight()), parameter);
                default -> false;
            };
        }
        return safeValue(result, parameter);
    }

    private static boolean safeValue(Expression value, String parameter) {
        if (value == null || value.isNullLiteralExpr()) {
            return false;
        }
        if (value instanceof NameExpr name && name.getNameAsString().equals(parameter)) {
            return true;
        }
        return value.isLiteralExpr() || ConstantValues.evaluate(value).isPresent();
    }

    public static boolean reference(Expression argument, String name) {
        if (!(argument instanceof MethodReferenceExpr reference) || !reference.getIdentifier().equals(name)) {
            return false;
        }
        Expression owner = reference.getScope();
        if (owner.isTypeExpr()) {
            Type type = owner.asTypeExpr().getType();
            return LibraryTypes.isType(type, "reactor.core.publisher.Mono")
                    || LibraryTypes.isType(type, "reactor.core.publisher.Flux");
        }
        return ReactorSources.named(owner, "reactor.core.publisher.Mono")
                || ReactorSources.named(owner, "reactor.core.publisher.Flux");
    }
}

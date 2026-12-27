package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.List;
import java.util.Set;

/** Вычисляет предел повторов перед передачей BackOff обработчику Spring Kafka. */
public final class KafkaBackOff {
    private static final String PACKAGE = "org.springframework.util.backoff.";
    private static final Set<String> LIMITS = Set.of("setMaxAttempts", "setMaxElapsedTime");

    private KafkaBackOff() {
    }

    public static boolean unbounded(Review scan, ObjectCreationExpr handler) {
        if (handler.getArguments().isEmpty() || overridden(handler)) {
            return false;
        }
        for (Expression argument : handler.getArguments()) {
            if (unbounded(scan, argument, handler, 0)) {
                return true;
            }
        }
        return false;
    }

    private static boolean unbounded(Review scan, Expression argument, Node use, int depth) {
        Expression value = LocalTypes.initialExpression(argument);
        if (value instanceof MethodCallExpr call && depth < 4) {
            MethodDeclaration factory = Evidence.target(scan, call).orElse(null);
            if (factory == null || !call.getArguments().isEmpty() || factory.getBody().isEmpty()) {
                return false;
            }
            List<ReturnStmt> exits = factory.getBody().get().findAll(ReturnStmt.class,
                    exit -> !Nodes.isInNestedScope(exit, factory) && !ConstantValues.isUnreachable(exit, factory));
            if (exits.size() != 1 || exits.getFirst().getExpression().isEmpty()
                    || !updates(call, use).isEmpty()) {
                return false;
            }
            ReturnStmt result = exits.getFirst();
            return unbounded(scan, result.getExpression().get(), result, depth + 1);
        }
        if (!(value instanceof ObjectCreationExpr policy)) {
            return false;
        }
        String type = policy.getType().getNameAsString();
        boolean exponential = type.equals("ExponentialBackOff");
        if ((!exponential && !type.equals("FixedBackOff")) || !LibraryTypes.isType(policy.getType(), PACKAGE + type)
                || policy.getAnonymousClassBody().isPresent()) {
            return false;
        }
        boolean attempts = exponential || policy.getArguments().size() < 2 || maximum(policy.getArgument(1), false, 0);
        boolean elapsed = true;
        for (MethodCallExpr setter : updates(policy, use)) {
            boolean time = Evidence.named(setter, "setMaxElapsedTime");
            boolean unlimited = direct(setter, use) && maximum(setter.getArgument(0), exponential && !time, 0);
            if (time) {
                elapsed = unlimited;
            } else {
                attempts = unlimited;
            }
        }
        return attempts && elapsed;
    }

    private static List<MethodCallExpr> updates(Expression policy, Node use) {
        BlockStmt body = use.findAncestor(BlockStmt.class).orElse(null);
        if (body == null || policy.getParentNode().orElse(null) == use) {
            return List.of();
        }
        return policy.findAncestor(BlockStmt.class).orElse(body).findAll(MethodCallExpr.class, call ->
                LIMITS.contains(call.getNameAsString()) && call.getArguments().size() == 1
                        && Evidence.between(policy, call, use) && !Nodes.isInNestedScope(call, policy.findAncestor(BlockStmt.class).orElse(body))
                        && !ConstantValues.isUnreachable(call, body)
                        && call.getScope().map(LocalTypes::initialExpression).orElse(null) == policy);
    }

    private static boolean direct(MethodCallExpr setter, Node use) {
        Statement statement = setter.findAncestor(Statement.class).orElse(null);
        return statement != null && statement.isExpressionStmt()
                && statement.getParentNode().orElse(null) == use.findAncestor(BlockStmt.class).orElse(null);
    }

    private static boolean overridden(ObjectCreationExpr handler) {
        BlockStmt body = handler.findAncestor(BlockStmt.class).orElse(null);
        if (body == null) {
            return false;
        }
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            if (!Evidence.before(handler, call) || Nodes.isInNestedScope(call, body)
                    || ConstantValues.isUnreachable(call, body) || call.getScope().isEmpty()) {
                continue;
            }
            if (Evidence.named(call, "setBackOffFunction", "setBackOff")
                    && LocalTypes.initialExpression(call.getScope().get()) == handler) {
                return true;
            }
            if (LIMITS.contains(call.getNameAsString())) {
                Expression receiver = LocalTypes.initialExpression(call.getScope().get());
                if (handler.getArguments().stream().map(LocalTypes::initialExpression).anyMatch(value -> value == receiver)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean maximum(Expression value, boolean integer, int depth) {
        Expression source = LocalTypes.initialExpression(value);
        long limit = integer ? Integer.MAX_VALUE : Long.MAX_VALUE;
        if (ConstantValues.evaluate(source).filter(Number.class::isInstance)
                .map(Number.class::cast).map(number -> number.longValue() == limit).orElse(false)) {
            return true;
        }
        if (source.isFieldAccessExpr()) {
            FieldAccessExpr field = source.asFieldAccessExpr();
            String owner = field.getScope().toString();
            if (field.getNameAsString().equals("MAX_VALUE")) {
                String type = integer ? "Integer" : "Long";
                return owner.equals("java.lang." + type) || owner.equals(type)
                        && LibraryTypes.imported(source, "java.lang." + type, type);
            }
            if (field.getNameAsString().equals("UNLIMITED_ATTEMPTS")) {
                return owner.equals(PACKAGE + "FixedBackOff") || owner.equals("FixedBackOff")
                        && LibraryTypes.imported(source, PACKAGE + "FixedBackOff", "FixedBackOff");
            }
        }
        if (source.isNameExpr() && source.asNameExpr().getNameAsString().equals("UNLIMITED_ATTEMPTS")
                && LocalTypes.findDeclaration(source).isEmpty()) {
            return source.findCompilationUnit().filter(unit -> unit.getImports().stream()
                    .anyMatch(item -> item.isStatic() && (item.getNameAsString().equals(PACKAGE + "FixedBackOff.UNLIMITED_ATTEMPTS")
                            || item.isAsterisk() && item.getNameAsString().equals(PACKAGE + "FixedBackOff")))).isPresent();
        }
        if (depth < 4) {
            VariableDeclarator constant = LocalTypes.findDeclaration(source).filter(VariableDeclarator.class::isInstance)
                    .map(VariableDeclarator.class::cast).orElse(null);
            if (constant != null && constant.getParentNode().filter(FieldDeclaration.class::isInstance)
                    .map(FieldDeclaration.class::cast).filter(FieldDeclaration::isFinal).isPresent()) {
                return constant.getInitializer().filter(expr -> maximum(expr, integer, depth + 1)).isPresent();
            }
        }
        return false;
    }
}

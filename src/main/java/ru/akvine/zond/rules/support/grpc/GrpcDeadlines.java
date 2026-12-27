package ru.akvine.zond.rules.support.grpc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Относительный срок истекает относительно вызова withDeadlineAfter, в том числе у сохранённого stub. */
public final class GrpcDeadlines {
    private static final Set<String> REQUEST_SCOPES = Set.of("RequestScope", "SessionScope", "Scope");
    private static final Set<String> DURATION_FACTORIES = Set.of(
            "ofMillis", "ofNanos", "ofSeconds", "ofMinutes", "ofHours", "ofDays");

    private GrpcDeadlines() {
    }

    public static boolean expired(MethodCallExpr setting) {
        Expression amount = amount(setting);
        if (amount == null) {
            return false;
        }
        Expression source = LocalTypes.initialExpression(amount);
        if (source instanceof FieldAccessExpr field && field.getNameAsString().equals("ZERO")
                && GrpcTypes.owner(field.getScope(), "java.time.Duration")) {
            return true;
        }
        if (source instanceof MethodCallExpr call && DURATION_FACTORIES.contains(call.getNameAsString())
                && call.getArguments().size() == 1
                && call.getScope().filter(scope -> GrpcTypes.owner(scope, "java.time.Duration")).isPresent()) {
            source = call.getArgument(0);
        }
        return ConstantValues.evaluate(source).filter(Number.class::isInstance)
                .map(Number.class::cast).map(value -> value.longValue() <= 0).orElse(false);
    }

    private static Expression amount(MethodCallExpr setting) {
        if (setting.getArguments().isEmpty()) {
            return null;
        }
        Expression value = LocalTypes.initialExpression(setting.getArgument(0));
        if (Evidence.named(setting, "withDeadlineAfter")) {
            return value;
        }
        if (Evidence.named(setting, "withDeadline") && value instanceof MethodCallExpr after
                && GrpcTypes.relativeDeadline(after)) {
            return after.getArgument(0);
        }
        return null;
    }

    public static boolean retained(MethodCallExpr setting) {
        if (amount(setting) == null || setting.findAncestor(LambdaExpr.class).isPresent()
                || Messaging.ownerOf(setting).filter(owner -> Annotations.hasAny(owner, REQUEST_SCOPES)).isPresent()) {
            return false;
        }
        FieldDeclaration field = setting.findAncestor(FieldDeclaration.class).orElse(null);
        if (field != null && field.getVariables().stream().anyMatch(variable ->
                variable.getInitializer().filter(value -> contains(value, setting)).isPresent())) {
            return true;
        }
        ConstructorDeclaration constructor = setting.findAncestor(ConstructorDeclaration.class).orElse(null);
        if (constructor != null) {
            return writesField(constructor.getBody(), setting);
        }
        MethodDeclaration method = Evidence.method(setting).orElse(null);
        if (method == null || method.getBody().isEmpty()) {
            return false;
        }
        if (Annotations.has(method, "Bean") && !Annotations.hasAny(method, REQUEST_SCOPES)) {
            return method.findFirst(ReturnStmt.class, exit -> !Nodes.isInNestedScope(exit, method)
                    && exit.getExpression().filter(value -> contains(value, setting)).isPresent()).isPresent();
        }
        return Annotations.has(method, "PostConstruct") && writesField(method.getBody().get(), setting);
    }

    private static boolean writesField(BlockStmt body, MethodCallExpr setting) {
        return body.findFirst(AssignExpr.class, assign -> assign.getOperator() == AssignExpr.Operator.ASSIGN
                && !Nodes.isInNestedScope(assign, body) && !ConstantValues.isUnreachable(assign, body)
                && LocalTypes.findDeclaration(assign.getTarget()).flatMap(Node::getParentNode)
                .filter(FieldDeclaration.class::isInstance).isPresent() && contains(assign.getValue(), setting)).isPresent();
    }

    private static boolean contains(Expression value, MethodCallExpr setting) {
        Expression current = value;
        for (int step = 0; step < 32; step++) {
            current = LocalTypes.initialExpression(current);
            if (current == setting) {
                return true;
            }
            if (!(current instanceof MethodCallExpr call) || call.getScope().isEmpty()
                    || !GrpcTypes.CONFIGURATION.contains(call.getNameAsString())
                    || Evidence.named(call, "withDeadline", "withDeadlineAfter")) {
                return false;
            }
            current = call.getScope().get();
        }
        return false;
    }
}

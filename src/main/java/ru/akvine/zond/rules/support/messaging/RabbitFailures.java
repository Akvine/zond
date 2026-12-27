package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Решение о повторной доставке может быть выражено исключением даже при defaultRequeueRejected=false. */
public final class RabbitFailures {
    private static final String FORCED = "ImmediateRequeueAmqpException";
    private static final String TYPE = "org.springframework.amqp." + FORCED;
    private static final Set<String> CATCH = Set.of(FORCED, "AmqpException", "RuntimeException", "Exception", "Throwable");

    public record Requeue(ThrowStmt site, boolean bounded) {
    }

    private RabbitFailures() {
    }

    public static List<Requeue> decisions(MethodDeclaration listener) {
        List<Requeue> decisions = new ArrayList<>();
        collect(listener, false, decisions);
        ClassOrInterfaceDeclaration owner = Messaging.ownerOf(listener).orElse(null);
        if (owner == null || owner.findFirst(ObjectCreationExpr.class,
                value -> value.getType().getNameAsString().equals(FORCED)).isEmpty()) {
            return decisions;
        }
        for (MethodCallExpr call : listener.findAll(MethodCallExpr.class)) {
            if (call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()
                    || !escapes(call, listener)) {
                continue;
            }
            List<MethodDeclaration> targets = owner.getMethodsByName(call.getNameAsString()).stream()
                    .filter(target -> target != listener && target.getParameters().size() == call.getArguments().size())
                    .toList();
            if (targets.size() == 1) {
                collect(targets.getFirst(), RabbitRequeue.limited(call), decisions);
            }
        }
        return decisions;
    }

    private static void collect(MethodDeclaration method, boolean guarded, List<Requeue> decisions) {
        for (ThrowStmt statement : method.findAll(ThrowStmt.class)) {
            Expression value = LocalTypes.initialExpression(statement.getExpression());
            if (value instanceof ObjectCreationExpr create && create.getType().getNameAsString().equals(FORCED)
                    && LibraryTypes.isType(create.getType(), TYPE) && escapes(statement, method)) {
                decisions.add(new Requeue(statement, guarded || RabbitRequeue.limited(statement)));
            }
        }
    }

    private static boolean escapes(Node site, MethodDeclaration method) {
        if (Nodes.isInNestedScope(site, method) || ConstantValues.isUnreachable(site, method)) {
            return false;
        }
        Node scope = site.getParentNode().orElse(null);
        while (scope != null && scope != method) {
            if (scope instanceof TryStmt guard && Nodes.isInside(site, guard.getTryBlock())) {
                for (CatchClause handler : guard.getCatchClauses()) {
                    if (catchesRequeue(handler)) {
                        if (handler.findFirst(ThrowStmt.class, statement ->
                                LocalTypes.aliasRoot(statement.getExpression()).orElse(null) == handler.getParameter()
                                        && !Nodes.isInNestedScope(statement, handler)
                                        && !ConstantValues.isUnreachable(statement, handler)).isEmpty()) {
                            return false;
                        }
                        break;
                    }
                }
            }
            scope = scope.getParentNode().orElse(null);
        }
        return true;
    }

    private static boolean catchesRequeue(CatchClause handler) {
        Type type = handler.getParameter().getType();
        if (type.isUnionType()) {
            return type.asUnionType().getElements().stream().map(LocalTypes::typeName).anyMatch(CATCH::contains);
        }
        return CATCH.contains(LocalTypes.typeName(type));
    }
}

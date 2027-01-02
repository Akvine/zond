package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.BeanScopes;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;

/** Отдельно проверяем время жизни поля, способ получения его владельца и возможность сброса. */
public record FactoryCache(CallGraph graph, RepeatedExecutions repeated, MapperInitializers initializers) {
    public boolean retained(Expression creation) {
        if (stored(creation)) {
            return true;
        }
        if (!(creation.getParentNode().orElse(null) instanceof ReturnStmt)
                || !(Nodes.invocationOwner(creation).orElse(null) instanceof MethodDeclaration factory)
                || !factory.isPrivate() || graph.hasInitializerCall(factory)
                || !(factory.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
            return false;
        }
        List<CallGraph.Call> callers = graph.callsTo(factory);
        if (callers.isEmpty() || callers.size() > 16 || owner.findFirst(MethodReferenceExpr.class,
                ref -> ref.getIdentifier().equals(factory.getNameAsString())).isPresent()) {
            return false;
        }
        for (CallGraph.Call call : callers) {
            if (graph.targetsOf(call.site()).size() != 1 || !stored(call.site())) {
                return false;
            }
        }
        return true;
    }

    private boolean stored(Expression creation) {
        LazyFieldStore store = LazyFieldStore.of(creation);
        if (store == null || !(store.method().getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                || !(store.field().getParentNode().orElse(null) instanceof FieldDeclaration field)) {
            return false;
        }
        if (!field.isStatic() && (BeanScopes.isShortLived(owner) || initializers.instanceUse(field, owner) != null
                || changingReceiver(store.method()))) {
            return false;
        }
        for (AssignExpr assignment : owner.findAll(AssignExpr.class)) {
            if (assignment == store.write() || LazyFieldStore.variable(assignment.getTarget()) != store.field()) {
                continue;
            }
            if (!Nodes.unwrap(assignment.getValue()).isNullLiteralExpr()
                    || !(Nodes.invocationOwner(assignment).orElse(null) instanceof MethodDeclaration setter)
                    || setter == store.method() || setter.getParameters().size() != 1
                    || !setter.getNameAsString().startsWith("set") || repeated.repeated(assignment)
                    || repeated.origin(setter).isPresent()
                    || graph.callsTo(setter).stream().anyMatch(edge -> edge.caller() == store.method())) {
                return false;
            }
        }
        return true;
    }

    private boolean changingReceiver(MethodDeclaration method) {
        for (CallGraph.Call edge : graph.callsTo(method)) {
            MethodCallExpr call = edge.site();
            Expression receiver = call.getScope().map(Nodes::unwrap).orElse(null);
            if (receiver == null || receiver.isThisExpr() || receiver.isSuperExpr()) {
                continue;
            }
            Node iteration = Loops.enclosingIteration(call).orElse(null);
            if (iteration == null) {
                continue;
            }
            if (receiver.isObjectCreationExpr() || receiver.isMethodCallExpr() || receiver.isArrayAccessExpr()
                    || LocalTypes.findDeclaration(receiver).filter(node -> Nodes.isInside(node, iteration)).isPresent()) {
                return true;
            }
        }
        return false;
    }
}

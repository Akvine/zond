package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.TransactionalAnnotations;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Чтение через метод DAO. Значения связываются с конкретным вызовом, даже если у DAO несколько клиентов. */
public record ContextDelegates(CallGraph graph, ProjectClasses classes, OffsetProgress progress) {
    public ContextReads.Read read(MethodCallExpr caller) {
        MethodCallExpr call = caller;
        List<MethodCallExpr> path = new ArrayList<>();
        Map<Node, Expression> arguments = new IdentityHashMap<>();
        for (int depth = 0; depth < 4; depth++) {
            List<MethodDeclaration> targets = graph.targetsOf(call);
            if (targets.size() != 1) {
                return null;
            }
            MethodDeclaration target = targets.getFirst();
            String type = LocalTypes.typeName(target.getType());
            if (target.getBody().isEmpty() || target.getParameters().size() != call.getArguments().size()
                    || !type.equals("Stream") && (!ContextReads.PAGES.contains(type)
                    || Loops.enclosingIteration(caller).isEmpty()) || separate(call, target)) {
                return null;
            }
            List<ReturnStmt> exits = target.getBody().get().findAll(ReturnStmt.class, exit ->
                    !Nodes.isInNestedScope(exit, target) && !ConstantValues.isUnreachable(exit, null));
            if (exits.size() != 1 || exits.getFirst().getExpression().isEmpty()) {
                return null;
            }
            for (int i = 0; i < call.getArguments().size(); i++) {
                arguments.put(target.getParameter(i), call.getArgument(i));
            }
            Expression value = LocalTypes.initialExpression(exits.getFirst().getExpression().get());
            if (value instanceof MethodCallExpr view && Evidence.named(view, "getContent", "toList")
                    && view.getScope().isPresent()) {
                value = LocalTypes.initialExpression(view.getScope().get());
            }
            if (!(value instanceof MethodCallExpr nested) || nested == call || nested == caller) {
                return null;
            }
            path.add(nested);
            ContextReads reads = new ContextReads(classes, target, progress, caller, arguments);
            reads.index(ContextReads.calls(target));
            ContextReads.Read read = reads.at(nested);
            if (read != null) {
                return read.through(path);
            }
            call = nested;
        }
        return null;
    }

    public static boolean separate(MethodCallExpr call, MethodDeclaration target) {
        return call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()
                && TransactionalAnnotations.findEffective(target)
                .flatMap(TransactionalAnnotations::findOwnBehaviorPropagation).isPresent();
    }
}

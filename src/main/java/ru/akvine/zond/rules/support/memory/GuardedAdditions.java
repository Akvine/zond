package ru.akvine.zond.rules.support.memory;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Проверяет защиту внешнего вызова, когда коллекция инкапсулирована за интерфейсом. */
public final class GuardedAdditions {
    private GuardedAdditions() {
    }

    public static boolean onlyIfEmpty(Review scan, ClassOrInterfaceDeclaration owner, VariableDeclarator field,
                                      MethodDeclaration method, MethodCallExpr append) {
        if (method.isStatic() || CodeContexts.isCalledByFramework(method) || Nodes.isInNestedScope(append, method)
                || Nodes.enclosingLoop(append).isPresent()) {
            return false;
        }
        List<MethodDeclaration> queries = owner.getMethods().stream()
                .filter(candidate -> !candidate.isStatic() && candidate.getParameters().isEmpty())
                .filter(candidate -> empty(candidate, true, field) || empty(candidate, false, field)).toList();
        if (queries.isEmpty() || referenced(scan, owner, method)) {
            return false;
        }
        List<CallGraph.Call> callers = CallGraph.unambiguousIncoming(scan.context().sources()).uniqueCallsTo(method);
        if (callers.isEmpty()) {
            return false;
        }
        for (CallGraph.Call caller : callers) {
            MethodCallExpr use = caller.site();
            if (Nodes.isInNestedScope(use, caller.caller()) || Nodes.enclosingLoop(use).isPresent()
                    || !Guards.guardedByBranch(use, (test, truth) ->
                    provesEmpty(test, truth, use, queries, field))) {
                return false;
            }
        }
        return true;
    }

    private static boolean provesEmpty(Expression test, boolean truth, MethodCallExpr use,
                                       List<MethodDeclaration> queries, VariableDeclarator field) {
        if (!(test instanceof MethodCallExpr predicate) || !predicate.getArguments().isEmpty()
                || !ReferenceOrigins.sameReceiver(use, predicate)) {
            return false;
        }
        return queries.stream().filter(method -> method.getNameAsString().equals(predicate.getNameAsString()))
                .anyMatch(method -> empty(method, truth, field));
    }

    private static boolean empty(MethodDeclaration query, boolean truth, VariableDeclarator field) {
        BlockStmt body = query.getBody().orElse(null);
        return body != null && body.getStatements().size() == 1 && body.getStatement(0) instanceof ReturnStmt result
                && result.getExpression().filter(condition -> Guards.implies(condition, truth, (test, value) ->
                value && test instanceof MethodCallExpr call && call.getNameAsString().equals("isEmpty")
                        && call.getArguments().isEmpty() && call.getScope().map(ReferenceOrigins::identity)
                        .orElse(null) == field)).isPresent();
    }

    private static boolean referenced(Review scan, ClassOrInterfaceDeclaration owner, MethodDeclaration method) {
        Set<String> types = new HashSet<>();
        types.add(owner.getNameAsString());
        owner.getImplementedTypes().forEach(type -> types.add(type.getNameAsString()));
        for (SourceFile source : scan.context().sources()) {
            for (MethodReferenceExpr ref : source.nodesOf(MethodReferenceExpr.class)) {
                if (method.getNameAsString().equals(ref.getIdentifier()) && (ref.getScope().isThisExpr()
                        || types.contains(LocalTypes.typeOf(ref.getScope()).orElse(ref.getScope().toString())))) {
                    return true;
                }
            }
        }
        return false;
    }
}

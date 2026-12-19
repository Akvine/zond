package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Небольшое число соседей на каждом шаге не ограничивает число шагов рекурсивного обхода. */
public final class RecursiveLookup {
    private static final Set<String> ADD = Set.of("add", "addAll", "addFirst", "addLast");
    private static final Set<String> SHRINK = Set.of("clear", "remove", "removeIf", "removeAll",
            "removeFirst", "removeLast", "retainAll", "pop");

    private RecursiveLookup() {
    }

    public static Optional<MethodCallExpr> find(KeyLookups.Lookup lookup) {
        if (!(LocalTypes.findDeclaration(lookup.collection()).orElse(null) instanceof Parameter list)
                || !(list.getParentNode().orElse(null) instanceof MethodDeclaration method)
                || !(method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                || Nodes.isInNestedScope(lookup.place(), method) || !LinearSources.isList(lookup.collection())
                || lookup.keys().stream().allMatch(key -> ConstantValues.evaluate(key).isPresent())) {
            return Optional.empty();
        }
        int position = method.getParameters().indexOf(list);
        MethodCallExpr call = method.findFirst(MethodCallExpr.class,
                candidate -> recursive(candidate, method, owner, list, position)).orElse(null);
        if (call == null || !keepsList(method, owner, list, position)) {
            return Optional.empty();
        }
        boolean grows = false;
        for (MethodCallExpr change : method.findAll(MethodCallExpr.class)) {
            String name = change.getNameAsString();
            if ((!ADD.contains(name) && !SHRINK.contains(name)) || Nodes.isInNestedScope(change, method)
                    || change.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) != list) {
                continue;
            }
            if (SHRINK.contains(name)) {
                return Optional.empty();
            }
            grows = true;
        }
        return grows ? Optional.of(call) : Optional.empty();
    }

    // Допускаем visited = visit(child, visited), только если visit возвращает тот же параметр.
    private static boolean keepsList(MethodDeclaration method, TypeDeclaration<?> owner, Parameter list, int position) {
        if (!ConstantValues.isReassigned(list)) {
            return true;
        }
        for (AssignExpr assignment : method.findAll(AssignExpr.class)) {
            if (LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == list
                    && (!(Nodes.unwrap(assignment.getValue()) instanceof MethodCallExpr call)
                            || !recursive(call, method, owner, list, position))) {
                return false;
            }
        }
        List<ReturnStmt> returns = method.findAll(ReturnStmt.class, statement -> !Nodes.isInNestedScope(statement, method));
        return !returns.isEmpty() && returns.stream()
                .allMatch(statement -> statement.getExpression().flatMap(LocalTypes::findDeclaration).orElse(null) == list);
    }

    private static boolean recursive(MethodCallExpr call, MethodDeclaration method, TypeDeclaration<?> owner,
                                     Parameter list, int position) {
        if (!method.getNameAsString().equals(call.getNameAsString()) || call.getArguments().size() != method.getParameters().size()
                || call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()
                || LocalTypes.findDeclaration(call.getArgument(position)).orElse(null) != list
                || Nodes.isInNestedScope(call, method)) {
            return false;
        }
        List<MethodDeclaration> candidates = DeclaredMembers.of(owner).methods(method.getNameAsString()).stream()
                .filter(overload -> MethodCalls.matches(overload, call)).toList();
        return MethodCalls.selectOverload(call, candidates).orElse(null) == method;
    }
}

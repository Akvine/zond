package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Дедупликация есть только тогда, когда вставка зависит от отсутствия того же элемента. */
public final class CheckThenAdd {
    private static final Set<String> WRITES = Set.of("add", "addAll", "addFirst", "addLast", "set", "remove",
            "removeIf", "removeAll", "retainAll", "clear", "replaceAll", "removeFirst", "removeLast");

    private CheckThenAdd() {
    }

    public record ListAddition(MethodCallExpr add, boolean repeated) {
    }

    /** Одна точка выбора между общим поиском и более точным советом по удалению повторов. */
    public static Optional<ListAddition> listAddition(MethodCallExpr contains) {
        Expression receiver = contains.getScope().orElse(null);
        if (receiver == null || !contains.getNameAsString().equals("contains")
                || !LinearSources.isList(receiver) || TestClasses.isInside(contains)) {
            return Optional.empty();
        }
        Node declared = LocalTypes.aliasRoot(receiver).orElse(null);
        if (declared == null || LinearSources.isSmall(declared)) {
            return Optional.empty();
        }
        boolean field = declared.getParentNode().orElse(null) instanceof FieldDeclaration;
        boolean repeated = LinearSources.repeatedDeclaration(contains, declared).isPresent();
        if (!repeated && !field) {
            return Optional.empty();
        }
        return addAfter(contains).map(add -> new ListAddition(add, repeated));
    }

    public static Optional<MethodCallExpr> addAfter(MethodCallExpr contains) {
        if (!contains.getNameAsString().equals("contains") || contains.getArguments().size() != 1
                || contains.getScope().isEmpty()) {
            return Optional.empty();
        }
        Node scope = SharedState.execution(contains);
        if (scope == null || ConstantValues.isUnreachable(contains, scope)) {
            return Optional.empty();
        }
        MapAccess pair = new MapAccess(contains);
        List<MethodCallExpr> writes = new ArrayList<>();
        for (MethodCallExpr call : scope.findAll(MethodCallExpr.class)) {
            if (WRITES.contains(call.getNameAsString()) && call.getScope().isPresent()
                    && SharedState.execution(call) == scope && Evidence.before(contains, call)
                    && !ConstantValues.isUnreachable(call, scope)) {
                writes.add(call);
            }
        }
        for (MethodCallExpr candidate : writes) {
            if (candidate.getNameAsString().equals("add") && candidate.getArguments().size() == 1
                    && Guards.guardedByBranch(candidate, (part, truth) -> !truth && part == contains)
                    && pair.sameEntry(candidate) && unchanged(pair, contains, candidate, writes)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    public static boolean unchanged(MapAccess pair, MethodCallExpr contains, MethodCallExpr candidate,
                                    List<MethodCallExpr> writes) {
        Expression receiver = contains.getScope().orElseThrow();
        for (MethodCallExpr write : writes) {
            if (write != candidate && Evidence.before(write, candidate)
                    && pair.same(receiver, write.getScope().orElseThrow())) {
                return false;
            }
        }
        return true;
    }
}

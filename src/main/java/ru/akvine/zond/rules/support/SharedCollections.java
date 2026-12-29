package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;

import java.util.Set;

/** Представление и итератор изменяют исходную коллекцию. Конструктор копии разрывает эту связь. */
public final class SharedCollections {
    private static final Set<String> VIEWS = Set.of("subList", "keySet", "entrySet", "values", "headMap",
            "tailMap", "subMap", "descendingMap", "descendingSet", "subSet", "headSet", "tailSet",
            "navigableKeySet", "descendingKeySet", "iterator", "listIterator", "descendingIterator", "reversed");
    private static final Set<String> MUTATING = Set.of(
            "put", "putAll", "putIfAbsent", "computeIfAbsent", "computeIfPresent", "compute", "merge",
            "add", "addAll", "addFirst", "addLast", "remove", "removeAll", "removeIf", "removeFirst", "removeLast",
            "removeFirstOccurrence", "removeLastOccurrence", "clear", "push", "pop", "poll", "pollFirst", "pollLast",
            "offer", "offerFirst", "offerLast", "set", "setValue", "replace", "replaceAll", "retainAll",
            "sort", "pollFirstEntry", "pollLastEntry");
    private static final Set<String> ALGORITHMS = Set.of(
            "addAll", "sort", "reverse", "rotate", "shuffle", "copy", "fill", "swap", "replaceAll");

    private SharedCollections() {
    }

    public static boolean writes(String method) {
        return MUTATING.contains(method);
    }

    public static boolean algorithm(MethodCallExpr call) {
        return !call.getArguments().isEmpty() && ALGORITHMS.contains(call.getNameAsString())
                && LibrarySymbols.on(call, "java.util.Collections");
    }

    public static Node root(Expression expression) {
        return root(expression, 0);
    }

    public static Node root(MethodReferenceExpr reference) {
        Expression receiver = Nodes.unwrap(reference.getScope());
        if (!receiver.isTypeExpr()) {
            return root(receiver);
        }
        String name = LocalTypes.typeName(receiver.asTypeExpr().getType());
        return LocalTypes.findDeclaration(reference, name).map(node -> origin(node, 0)).orElse(null);
    }

    public static Node root(Expression expression, int depth) {
        if (depth > 12) {
            return null;
        }
        Expression current = Nodes.unwrap(expression);
        if (current instanceof MethodCallExpr call && VIEWS.contains(call.getNameAsString())
                && call.getScope().isPresent()) {
            return root(call.getScope().get(), depth + 1);
        }
        return LocalTypes.findDeclaration(current).map(node -> origin(node, depth)).orElse(null);
    }

    public static Node origin(Node declared, int depth) {
        if (!(declared instanceof VariableDeclarator variable) || variable.getInitializer().isEmpty()
                || !(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || ConstantValues.isReassigned(variable)) {
            return declared;
        }
        Expression initial = Nodes.unwrap(variable.getInitializer().get());
        if (initial.isNameExpr() || initial.isFieldAccessExpr()
                || initial instanceof MethodCallExpr call && VIEWS.contains(call.getNameAsString())) {
            Node target = root(initial, depth + 1);
            if (target != null) {
                return target;
            }
        }
        return declared;
    }
}

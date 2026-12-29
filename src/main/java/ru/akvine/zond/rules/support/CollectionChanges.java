package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Индекс операций, способных уменьшить коллекцию или заменить её элементы, с учётом локальных ссылок. */
public final class CollectionChanges {
    private static final Set<String> REMOVALS = Set.of("remove", "removeFirst", "removeLast", "clear", "poll",
            "pollFirst", "pollLast", "pop");
    private static final Set<String> CONDITIONAL = Set.of("removeIf", "removeAll", "retainAll", "drainTo");
    private static final Set<String> REPLACEMENTS = Set.of("set", "replace", "replaceAll");
    private static final Set<String> VIEWS = Set.of("subList", "reversed", "iterator", "listIterator", "descendingIterator");
    private static final DataKey<Map<Node, List<MethodCallExpr>>> INDEX = new DataKey<>() {};

    private CollectionChanges() {
    }

    public static boolean removedBefore(Expression variable, Expression read) {
        for (MethodCallExpr change : writes(variable)) {
            if (REMOVALS.contains(change.getNameAsString()) && Evidence.before(change, read)
                    && !Branches.areExclusive(change, variable)) {
                return true;
            }
        }
        return false;
    }

    public static boolean unchanged(Expression variable, Node proof, Node use, boolean contents) {
        for (MethodCallExpr change : writes(variable)) {
            if ((contents || !REPLACEMENTS.contains(change.getNameAsString()))
                    && Evidence.between(proof, change, use)) {
                return false;
            }
        }
        return true;
    }

    public static boolean same(Expression before, Expression after) {
        Expression first = LocalTypes.aliasReference(before);
        Expression second = LocalTypes.aliasReference(after);
        if (first instanceof NameExpr name && second instanceof NameExpr use) {
            return AssertedValues.sameValue(name, use);
        }
        return first.isFieldAccessExpr() && first.asFieldAccessExpr().getScope().isThisExpr()
                && first.equals(second) && LocalTypes.findDeclaration(first)
                .filter(field -> !ConstantValues.isReassigned(field)).isPresent();
    }

    public static List<MethodCallExpr> writes(Expression variable) {
        Node root = LocalTypes.aliasRoot(variable).orElse(null);
        Node owner = Nodes.localBindingScope(variable).orElse(null);
        if (root == null || owner == null) {
            return List.of();
        }
        return index(owner).getOrDefault(root, List.of());
    }

    public static Map<Node, List<MethodCallExpr>> index(Node owner) {
        synchronized (owner) {
            if (owner.containsData(INDEX)) {
                return owner.getData(INDEX);
            }
        }
        Map<Node, List<MethodCallExpr>> changes = new IdentityHashMap<>();
        for (MethodCallExpr call : owner.findAll(MethodCallExpr.class)) {
            String name = call.getNameAsString();
            if ((!REMOVALS.contains(name) && !CONDITIONAL.contains(name) && !REPLACEMENTS.contains(name))
                    || call.getScope().isEmpty()) {
                continue;
            }
            Expression receiver = Nodes.unwrap(call.getScope().get());
            for (int step = 0; step < 6; step++) {
                LocalTypes.aliasRoot(receiver).ifPresent(root -> changes.computeIfAbsent(root,
                        ignored -> new ArrayList<>()).add(call));
                if (!(LocalTypes.initialExpression(receiver) instanceof MethodCallExpr view)
                        || !VIEWS.contains(view.getNameAsString()) || view.getScope().isEmpty()) {
                    break;
                }
                receiver = Nodes.unwrap(view.getScope().get());
            }
        }
        synchronized (owner) {
            owner.setData(INDEX, changes);
        }
        return changes;
    }
}

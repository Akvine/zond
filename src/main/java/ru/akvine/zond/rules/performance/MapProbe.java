package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.rules.support.CollectionKinds;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MapAccess;
import ru.akvine.zond.rules.support.MapKeyExpressions;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.QueryRead;
import ru.akvine.zond.rules.support.SharedState;

import java.util.Set;

/** Одна запись карты между двумя обращениями. Учитывает снимок ключа и изменения объекта, из которого он получен. */
public final class MapProbe {
    private static final Set<String> MAP_TYPES = Set.of("Map", "HashMap", "LinkedHashMap", "TreeMap",
            "SortedMap", "NavigableMap", "EnumMap", "IdentityHashMap", "WeakHashMap", "Hashtable", "SequencedMap");
    private final MethodCallExpr check;
    private final Expression receiver;
    private final MapAccess map;

    public MapProbe(MethodCallExpr check) {
        this.check = check;
        this.receiver = receiver(check);
        this.map = new MapAccess(check);
    }

    public static Expression receiver(MethodCallExpr call) {
        Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
        if (scope != null && call.getNameAsString().equals("contains")) {
            Expression source = LocalTypes.initialExpression(scope);
            return source instanceof MethodCallExpr view && Evidence.named(view, "keySet", "navigableKeySet")
                    && view.getArguments().isEmpty() ? view.getScope().map(Nodes::unwrap).orElse(null) : null;
        }
        return scope;
    }

    public static boolean plainMap(Expression value) {
        if (value == null || !value.isNameExpr() && !value.isFieldAccessExpr()) {
            return false;
        }
        Expression source = LocalTypes.aliasReference(value);
        return LibraryTypes.matches(source, MAP_TYPES) && !CollectionKinds.isConcurrentMap(source);
    }

    public boolean sameEntry(MethodCallExpr use) {
        if (use.getScope().isEmpty() || use.getArguments().isEmpty() || !map.same(receiver, use.getScope().get())) {
            return false;
        }
        Expression first = check.getArgument(0);
        Expression second = use.getArgument(0);
        if (map.same(first, second)) {
            return true;
        }
        Expression left = key(first);
        Expression right = key(second);
        if (left.isArrayAccessExpr() && right.isArrayAccessExpr()) {
            return map.same(left.asArrayAccessExpr().getName(), right.asArrayAccessExpr().getName())
                    && map.same(left.asArrayAccessExpr().getIndex(), right.asArrayAccessExpr().getIndex());
        }
        if (left.isFieldAccessExpr() && right.isFieldAccessExpr()) {
            return left.asFieldAccessExpr().getNameAsString().equals(right.asFieldAccessExpr().getNameAsString())
                    && map.same(left.asFieldAccessExpr().getScope(), right.asFieldAccessExpr().getScope());
        }
        if (left instanceof MethodCallExpr getter && right instanceof MethodCallExpr later
                && getter.getArguments().isEmpty() && later.getArguments().isEmpty()
                && getter.getNameAsString().equals(later.getNameAsString())
                && getter.getScope().isPresent() && later.getScope().isPresent()
                && component(getter) && map.same(getter.getScope().get(), later.getScope().get())) {
            return true;
        }
        return (first != left || second != right) && map.same(left, right);
    }

    public static boolean component(MethodCallExpr call) {
        TypeDeclaration<?> owner = call.getScope().map(QueryRead::owner).orElse(null);
        return owner != null && owner.isRecordDeclaration() && owner.asRecordDeclaration().getParameters().stream()
                .anyMatch(component -> component.getNameAsString().equals(call.getNameAsString()));
    }

    public static Expression key(Expression value) {
        Expression source = LocalTypes.initialExpression(value);
        if (source instanceof MethodCallExpr call && (MapKeyExpressions.repeatable(call) || component(call))
                || source.isFieldAccessExpr() || source.isArrayAccessExpr()) {
            return source;
        }
        return value;
    }

    public boolean changedBefore(MethodCallExpr later) {
        Node boundary = SharedState.execution(check);
        if (boundary == null || !ReadPaths.compatible(check, later)) {
            return true;
        }
        Node mapBinding = ArgumentWrites.binding(receiver);
        Expression original = key(check.getArgument(0));
        Node keyBinding = ArgumentWrites.binding(original);
        Node start = Evidence.before(original, check) ? original : check;
        return boundary.findFirst(Node.class, node -> (node instanceof MethodCallExpr || node instanceof AssignExpr
                || node instanceof UnaryExpr) && SharedState.execution(node) == boundary && Evidence.between(start, node, later)
                && changes(node, mapBinding, keyBinding, later)).isPresent();
    }

    public boolean changes(Node node, Node mapBinding, Node keyBinding, MethodCallExpr later) {
        if (node == check || node == later || Nodes.isInside(node, check)) {
            return false;
        }
        if (node instanceof MethodCallExpr call) {
            if (ArgumentWrites.setter(call) && call.getScope().isPresent()) {
                Node subject = ArgumentWrites.binding(call.getScope().get());
                if (subject != null && (subject == mapBinding || subject == keyBinding)) {
                    return true;
                }
            }
            for (int index = 0; index < call.getArguments().size(); index++) {
                Node value = ArgumentWrites.binding(call.getArgument(index));
                if (value != null && (value == mapBinding || value == keyBinding)
                        && new ArgumentWrites().modifies(call, index)) {
                    return true;
                }
            }
            return false;
        }
        Expression target = null;
        if (node instanceof AssignExpr assignment) {
            target = Nodes.unwrap(assignment.getTarget());
        } else if (node instanceof UnaryExpr unary && ArgumentWrites.step(unary)) {
            target = Nodes.unwrap(unary.getExpression());
        }
        if (target == null || target.isNameExpr()) {
            return false;
        }
        Node changed = ArgumentWrites.binding(target);
        return changed != null && (changed == mapBinding || changed == keyBinding);
    }
}

package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MapAccess;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** В каких ветках значение вычисляется при уже заполненной записи. */
public final class MapFallback {
    private static final Set<String> WRITES = Set.of("put", "putAll", "putIfAbsent", "merge",
            "compute", "computeIfAbsent", "replaceAll");
    private final MethodCallExpr call;
    private final Expression map;
    private LocalMapEntry.State state;

    public MapFallback(MethodCallExpr call, Expression map) {
        this.call = call;
        this.map = map;
    }

    public static MapFallback of(MethodCallExpr call) {
        String name = call.getNameAsString();
        if ((!name.equals("getOrDefault") && !name.equals("putIfAbsent")) || call.getArguments().size() != 2) {
            return null;
        }
        Expression receiver = call.getScope().map(Nodes::unwrap).orElse(null);
        if (receiver == null || call.getArgument(1).isLiteralExpr() || !LinearSources.isMap(receiver)) {
            return null;
        }
        return new MapFallback(call, receiver);
    }

    public LocalMapEntry.State state() {
        if (state == null) {
            state = new LocalMapEntry(call).before(map);
        }
        return state;
    }

    public boolean requiresDefault() {
        return state().usesFallback(call.getNameAsString());
    }

    public boolean dependsOnRepeatedKey() {
        return Loops.isRepeated(call) && LocalTypes.initialExpression(map) instanceof ObjectCreationExpr creation
                && LinearSources.mapType(creation.getType()) && new LocalMapEntry(call).initial(creation) == LocalMapEntry.State.ABSENT;
    }

    public boolean onlyOnMiss(Node operation) {
        return Guards.guardedByBranch(operation, this::absent);
    }

    public boolean absent(Expression condition, boolean truth) {
        if (condition instanceof MethodCallExpr test && test.getScope().isPresent()) {
            if (truth && test.getNameAsString().equals("isEmpty") && test.getArguments().isEmpty()) {
                return sameMap(test) && !writtenBetween(test);
            }
            return !truth && test.getNameAsString().equals("containsKey") && test.getArguments().size() == 1
                    && new MapAccess(test).sameEntry(call) && !writtenBetween(test);
        }
        if (condition instanceof BinaryExpr test && (test.getOperator() == BinaryExpr.Operator.EQUALS && truth
                || test.getOperator() == BinaryExpr.Operator.NOT_EQUALS && !truth)) {
            return nullRead(test.getLeft(), test.getRight()) || nullRead(test.getRight(), test.getLeft());
        }
        return false;
    }

    public boolean nullRead(Expression left, Expression right) {
        // getOrDefault возвращает сохранённый null. Для putIfAbsent такая же запись считается свободной.
        if (state() == LocalMapEntry.State.STORED_NULL && call.getNameAsString().equals("getOrDefault")) {
            return false;
        }
        return right.isNullLiteralExpr() && LocalTypes.initialExpression(left) instanceof MethodCallExpr read
                && read.getNameAsString().equals("get") && read.getArguments().size() == 1
                && new MapAccess(read).sameEntry(call) && !writtenBetween(read);
    }

    public boolean sameMap(MethodCallExpr test) {
        return test.getScope().filter(receiver -> new MapAccess(test).same(receiver, map)).isPresent();
    }

    public boolean writtenBetween(MethodCallExpr test) {
        Node scope = Nodes.localBindingScope(call).orElse(null);
        return scope != null && scope.findFirst(MethodCallExpr.class, candidate -> WRITES.contains(candidate.getNameAsString())
                && candidate != call && Evidence.between(test, candidate, call) && sameMap(candidate)).isPresent();
    }
}

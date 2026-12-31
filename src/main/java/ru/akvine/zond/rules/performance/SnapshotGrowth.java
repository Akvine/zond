package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.IterationUse;
import ru.akvine.zond.rules.support.IterationValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Нужны две повторяемые операции над одним накопителем — рост и чтение всего содержимого. */
public record SnapshotGrowth(Snapshot snapshot, AccumulatorLoop loop) {
    private static final Set<String> APPEND = Set.of("append", "appendCodePoint", "insert");
    private static final Set<String> WRITE = Set.of("write", "writeBytes");
    private static final Set<String> PUT = Set.of("put", "putIfAbsent", "computeIfAbsent", "merge");
    private static final Set<String> ADD = Set.of("add", "addAll", "addFirst", "addLast", "push",
            "offer", "offerFirst", "offerLast", "put", "putFirst", "putLast");
    private static final Set<String> SHRINK = Set.of("clear", "reset", "remove", "removeIf", "removeAll",
            "retainAll", "removeFirst", "removeLast", "poll", "pollFirst", "pollLast", "pop", "setSize",
            "setLength", "delete", "deleteCharAt", "replace", "drainTo", "take", "takeLast");

    public static boolean repeated(Snapshot copy) {
        if (copy == null || copy.source() == null) {
            return false;
        }
        AccumulatorLoop loop = AccumulatorLoop.find(copy.site(), copy.source()).orElse(null);
        return loop != null && new SnapshotGrowth(copy, loop).grows();
    }

    public boolean grows() {
        Set<String> operations = switch (snapshot.kind()) {
            case BYTES -> WRITE;
            case TEXT -> APPEND;
            case JOINER, COLLECTION -> ADD;
            case MAP -> PUT;
        };
        boolean added = false;
        for (MethodCallExpr site : loop.iteration().findAll(MethodCallExpr.class)) {
            if (Nodes.isInNestedScope(site, loop.iteration()) || ConstantValues.isUnreachable(site, loop.iteration())) {
                continue;
            }
            String name = site.getNameAsString();
            AccumulatorCall change = operations.contains(name) || SHRINK.contains(name)
                    ? new AccumulatorCall(site, null, site) : AccumulatorCall.mutation(site, loop);
            if (change == null || !change.receiver(loop)) {
                continue;
            }
            String action = change.operation().getNameAsString();
            if (SHRINK.contains(action) && shrinks(change)) {
                return false;
            }
            if (!added && operations.contains(action) && adds(change)) {
                added = true;
            }
        }
        return added;
    }

    public boolean shrinks(AccumulatorCall change) {
        // Однократная очистка посередине обхода оставляет два растущих фрагмента.
        return (!change.operation().getNameAsString().equals("replace") || snapshot.kind() == Snapshot.Kind.TEXT)
                && !IterationUse.small(change.site());
    }

    public boolean adds(AccumulatorCall change) {
        MethodCallExpr call = change.operation();
        if (call.getArguments().isEmpty() || loop.hasSizeLimit(change.site())
                || IterationUse.small(change.site()) || invariantAlternatives(change.site())) {
            return false;
        }
        Expression first = change.argument(0);
        if (snapshot.kind() == Snapshot.Kind.MAP) {
            return !constantKey(first);
        }
        if (snapshot.kind() == Snapshot.Kind.BYTES) {
            return call.getArguments().size() == 3 ? IterationBounds.nonNegative(change.argument(2)) != 0
                    : !AccumulatorLoop.isKnownEmpty(first);
        }
        if (call.getNameAsString().equals("addAll")) {
            Expression added = change.argument(call.getArguments().size() - 1);
            return !Snapshot.same(added, snapshot.source()) && !AccumulatorLoop.isKnownEmpty(added);
        }
        if (snapshot.kind() == Snapshot.Kind.COLLECTION) {
            return !LocalTypes.typeOf(snapshot.source()).filter(name -> name.endsWith("Set")).isPresent()
                    || !constantKey(first);
        }
        int index = call.getNameAsString().equals("insert") ? 1 : 0;
        if (call.getArguments().size() <= index) {
            return false;
        }
        Expression text = change.argument(index);
        if (Snapshot.same(text, snapshot.source()) || text instanceof MethodCallExpr conversion
                && conversion.getNameAsString().equals("toString")
                && conversion.getScope().filter(scope -> Snapshot.same(scope, snapshot.source())).isPresent()) {
            return false;
        }
        return snapshot.kind() == Snapshot.Kind.JOINER || !ConstantValues.evaluate(text).filter(""::equals).isPresent()
                && !AccumulatorLoop.isKnownEmpty(text);
    }

    public boolean constantKey(Expression expression) {
        if (expression.isLiteralExpr() || ConstantValues.evaluate(expression).isPresent()
                || IterationValues.fixed(loop.iteration(), expression) != null) {
            return true;
        }
        Node declared = LocalTypes.aliasRoot(expression).orElse(null);
        return declared != null && !Nodes.isInside(declared, loop.iteration()) && !ConstantValues.isReassigned(declared)
                && !(declared.getParentNode().orElse(null) instanceof FieldDeclaration);
    }

    /** В разных итерациях ветка может смениться, если условие зависит от очередного элемента. */
    public boolean invariantAlternatives(MethodCallExpr addition) {
        if (!Branches.areExclusive(addition, snapshot.site())) {
            return false;
        }
        for (Node node = addition; node != null && node != loop.iteration(); node = node.getParentNode().orElse(null)) {
            if (!(node instanceof IfStmt branch) || branch.getElseStmt().isEmpty()
                    || !Nodes.isInside(snapshot.site(), branch)
                    || Nodes.isInside(snapshot.site(), branch.getThenStmt()) == Nodes.isInside(addition, branch.getThenStmt())) {
                continue;
            }
            Expression guard = branch.getCondition();
            if (guard.findFirst(MethodCallExpr.class).isPresent() || guard.findFirst(Expression.class,
                    test -> test.isFieldAccessExpr() || test.isArrayAccessExpr()).isPresent()) {
                return false;
            }
            return guard.findFirst(NameExpr.class, name -> !constantKey(name)).isEmpty();
        }
        return false;
    }
}

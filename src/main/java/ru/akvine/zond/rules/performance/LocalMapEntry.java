package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MapAccess;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OptionalPresence;
import ru.akvine.zond.rules.support.SharedState;

import java.util.HashSet;
import java.util.Set;

/** Состояние одного ключа свежей локальной карты. Не переносим вывод через утечку ссылки или неизвестную запись. */
public final class LocalMapEntry {
    private static final Set<String> HASH_MAPS = Set.of("HashMap", "LinkedHashMap", "ConcurrentHashMap", "WeakHashMap");
    private static final Set<String> READS = Set.of("get", "getOrDefault", "containsKey", "containsValue", "size",
            "isEmpty", "toString", "equals", "hashCode");
    private static final Set<String> WRITES = Set.of("put", "putIfAbsent", "remove");
    private final MethodCallExpr use;
    private final Expression key;
    private final MapAccess access;

    public enum State {
        ABSENT, STORED_NULL, STORED_VALUE, PRESENT, UNKNOWN;

        public boolean usesFallback(String operation) {
            return this == ABSENT || this == STORED_NULL && operation.equals("putIfAbsent");
        }
    }

    public LocalMapEntry(MethodCallExpr use) {
        this.use = use;
        this.key = use.getArgument(0);
        access = new MapAccess(use);
    }

    public State before(Expression owner) {
        Expression initial = LocalTypes.initialExpression(owner);
        State state = initial(initial);
        if (state == State.UNKNOWN || initial == Nodes.unwrap(owner)) {
            return state;
        }
        if (!(LocalTypes.aliasRoot(owner).orElse(null) instanceof VariableDeclarator root)
                || !(root.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || ConstantValues.isReassigned(root)) {
            return State.UNKNOWN;
        }
        Node scope = Nodes.localBindingScope(root).orElse(null);
        if (scope == null) {
            return State.UNKNOWN;
        }
        Node loop = Loops.enclosingIteration(use).orElse(null);
        Node start = Loops.enclosingIteration(root).orElse(null);
        if (loop != null && start != loop && state == State.ABSENT) {
            return firstUseInLoop(root, scope, start, loop) ? State.ABSENT : State.UNKNOWN;
        }
        if (SharedState.execution(root) != SharedState.execution(use) || start != loop) {
            return State.UNKNOWN;
        }
        Set<String> names = new HashSet<>();
        names.add(root.getNameAsString());
        for (NameExpr name : scope.findAll(NameExpr.class)) {
            if (!names.contains(name.getNameAsString()) || !Evidence.between(root, name, use)
                    || LocalTypes.aliasRoot(name).orElse(null) != root) {
                continue;
            }
            Node parent = name.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator alias && alias.getParentNode().orElse(null) instanceof VariableDeclarationExpr
                    && !ConstantValues.isReassigned(alias)) {
                names.add(alias.getNameAsString());
                continue;
            }
            if (!(parent instanceof MethodCallExpr call) || call.getScope().orElse(null) != name) {
                return State.UNKNOWN;
            }
            if (READS.contains(call.getNameAsString())) {
                continue;
            }
            if (!unconditional(call)) {
                return State.UNKNOWN;
            }
            state = update(state, call);
            if (state == State.UNKNOWN) {
                return state;
            }
        }
        return state;
    }

    public boolean firstUseInLoop(VariableDeclarator root, Node scope, Node start, Node loop) {
        if (use.getNameAsString().equals("putIfAbsent")
                && (Loops.enclosingIteration(loop).orElse(null) != start || !DistinctKeys.iterated(loop, key))) {
            return false;
        }
        Node boundary = loop;
        Node parent = Loops.enclosingIteration(boundary).orElse(null);
        while (parent != null && parent != start) {
            boundary = parent;
            parent = Loops.enclosingIteration(boundary).orElse(null);
        }
        if (parent != start || SharedState.execution(root) != SharedState.execution(boundary)
                || SharedState.execution(root) != SharedState.execution(use) && !(loop instanceof LambdaExpr action
                        && action == SharedState.execution(use) && action.getParentNode().orElse(null) instanceof MethodCallExpr call
                        && (call.getNameAsString().equals("forEach") || call.getNameAsString().equals("forEachOrdered")))) {
            return false;
        }
        // Даже запись после проверяемого вызова может дать попадание на следующей итерации.
        for (NameExpr name : scope.findAll(NameExpr.class)) {
            if (!name.getNameAsString().equals(root.getNameAsString()) || Evidence.before(boundary, name)
                    || LocalTypes.findDeclaration(name).orElse(null) != root) {
                continue;
            }
            if (!(name.getParentNode().orElse(null) instanceof MethodCallExpr call)
                    || call.getScope().orElse(null) != name || call != use && !READS.contains(call.getNameAsString())) {
                return false;
            }
        }
        return true;
    }

    public State initial(Expression expression) {
        if (expression instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isEmpty()
                && LinearSources.libraryType(creation.getType(), HASH_MAPS)) {
            if (creation.getArguments().isEmpty() || creation.getArguments().size() > 1
                    || ConstantValues.evaluate(creation.getArgument(0)).filter(Number.class::isInstance).isPresent()
                    || LocalTypes.typeOf(creation.getArgument(0)).filter(type -> type.equals("int")).isPresent()) {
                return State.ABSENT;
            }
        }
        return contents(expression);
    }

    public State contents(Expression source) {
        if (!(Nodes.unwrap(source) instanceof MethodCallExpr call)) {
            return State.UNKNOWN;
        }
        if (call.getNameAsString().equals("emptyMap") && call.getArguments().isEmpty()
                && LibrarySymbols.on(call, "java.util.Collections")) {
            return State.ABSENT;
        }
        if (!call.getNameAsString().equals("of") || call.getArguments().size() % 2 != 0
                || !LibrarySymbols.on(call, "java.util.Map")) {
            return State.UNKNOWN;
        }
        for (int i = 0; i < call.getArguments().size(); i += 2) {
            Expression written = call.getArgument(i);
            if (access.same(written, key)) {
                return State.STORED_VALUE;
            }
            if (!different(written)) {
                return State.UNKNOWN;
            }
        }
        return State.ABSENT;
    }

    public boolean unconditional(MethodCallExpr call) {
        return call.getParentNode().orElse(null) instanceof ExpressionStmt statement
                && statement.getParentNode().orElse(null) instanceof BlockStmt block
                && Nodes.isInside(use, block) && Evidence.before(call, use);
    }

    public State update(State previous, MethodCallExpr call) {
        String name = call.getNameAsString();
        int count = call.getArguments().size();
        if (name.equals("clear") && count == 0) {
            return State.ABSENT;
        }
        if (name.equals("putAll") && count == 1) {
            State added = contents(call.getArgument(0));
            return added == State.ABSENT ? previous : added;
        }
        if (!WRITES.contains(name) || count != (name.equals("remove") ? 1 : 2)) {
            return State.UNKNOWN;
        }
        Expression current = call.getArgument(0);
        if (!access.same(current, key)) {
            return different(current) ? previous : State.UNKNOWN;
        }
        if (name.equals("remove")) {
            return State.ABSENT;
        }
        if (name.equals("putIfAbsent") && previous != State.ABSENT && previous != State.STORED_NULL) {
            return previous;
        }
        Expression value = call.getArgument(1);
        if (FallbackConditions.isNull(value)) {
            return State.STORED_NULL;
        }
        return OptionalPresence.notNull(LocalTypes.initialExpression(value)) ? State.STORED_VALUE : State.PRESENT;
    }

    /** Разные имена переменных не доказывают, что ключи различны. Сравниваем только известные значения. */
    public boolean different(Expression written) {
        Object left = ConstantValues.evaluate(access.origin(written)).orElse(null);
        Object right = ConstantValues.evaluate(access.origin(key)).orElse(null);
        return left != null && right != null && left.getClass() == right.getClass() && !left.equals(right);
    }
}

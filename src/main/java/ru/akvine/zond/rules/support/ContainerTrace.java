package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import ru.akvine.zond.rules.support.text.StringElements;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Воспроизводит локальные изменения до заданного чтения. При выходе ссылки за границы модели останавливается. */
public final class ContainerTrace {
    private static final int MAX_ACTIONS = 192;
    private static final Set<String> READS = Set.of("get", "getFirst", "getLast", "getOrDefault", "isEmpty",
            "size", "contains", "containsKey", "containsValue", "indexOf", "lastIndexOf", "stream", "parallelStream",
            "subList", "reversed", "listIterator", "iterator");

    private final Set<Node> aliases = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Node, Integer> cursors = new IdentityHashMap<>();
    private final ContainerCells cells;
    private final ArgumentFacts facts;

    public ContainerTrace(Node root, ContainerCells cells, ArgumentFacts facts) {
        this.cells = cells;
        this.facts = facts;
        aliases.add(root);
    }

    public static Expression element(Expression value, CallFrame frame, ElementHistory history) {
        ElementHistory.Access access = ElementHistory.Access.of(value);
        if (access == null) {
            return null;
        }
        Expression base = access.collection();
        for (int step = 0; step < 8; step++) {
            Expression parent = ElementHistory.backing(base);
            if (parent == null) {
                break;
            }
            base = parent;
        }
        if (!(ElementHistory.stableRoot(base) instanceof VariableDeclarator local)
                || local.getInitializer().isEmpty()) {
            return null;
        }
        Node owner = Nodes.enclosingCallable(local).orElse(null);
        if (owner == null || Nodes.enclosingCallable(value).orElse(null) != owner || Nodes.isInNestedScope(value, owner)
                || Nodes.enclosingLoop(value).filter(loop -> !Nodes.isInside(local, loop)).isPresent()) {
            return null;
        }
        ContainerCells cells = ContainerCells.initial(local.getInitializer().get());
        if (cells == null) {
            return null;
        }
        ContainerTrace trace = new ContainerTrace(local, cells, frame.facts());
        if (!trace.replay(history.events(owner), owner, local, value)) {
            return null;
        }
        if (base != access.collection()) {
            ContainerView view = ContainerView.resolve(access.collection(), trace::alias, cells.size(), frame.facts(), 0);
            if (view == null || view == ContainerView.UNKNOWN || access.key() == null) {
                return null;
            }
            return cells.at(view.address(StringElements.index(access.key(), frame.facts())));
        }
        return cells.selected(access.key(), frame.facts());
    }

    public boolean replay(List<Expression> actions, Node owner, VariableDeclarator local, Expression use) {
        int count = 0;
        for (Expression action : actions) {
            if (!Evidence.between(local, action, use)) {
                continue;
            }
            if (++count > MAX_ACTIONS) {
                return false;
            }
            if (Nodes.isInNestedScope(action, owner)) {
                if (action.findAncestor(LambdaExpr.class).filter(lambda ->
                        lambda.getParentNode().orElse(null) instanceof VariableDeclarator
                                || lambda.getParentNode().orElse(null) instanceof MethodCallExpr call
                                && call.getNameAsString().equals("forEach")).isPresent()) {
                    continue;
                }
                if (captures(action)) {
                    return false;
                }
                continue;
            }
            if (!facts.reachable(action, owner)) {
                continue;
            }
            boolean certain = !Branches.conditional(action, use, owner, true, facts);
            if (action instanceof MethodCallExpr call) {
                if (call.getNameAsString().equals("entrySet") && call.getScope().filter(this::alias).isPresent()
                        && call.getParentNode().orElse(null) instanceof ForEachStmt loop && loop.getIterable() == call) {
                    if (!Evidence.before(loop, use) || Branches.conditional(loop, use, owner, true, facts)
                            || !cells.replaceEntries(EntryUpdates.value(loop))) {
                        return false;
                    }
                    continue;
                }
                if (!invoke(call, certain)) {
                    return false;
                }
            } else if (action instanceof AssignExpr assignment) {
                if (!assign(assignment, certain)) {
                    return false;
                }
            } else if (action instanceof ObjectCreationExpr creation && creation.getArguments().stream().anyMatch(this::refers)) {
                return false;
            }
        }
        return true;
    }

    public boolean alias(Expression expression) {
        Node root = ElementHistory.root(expression);
        return root != null && aliases.contains(root);
    }

    public boolean captures(Expression expression) {
        return expression.findFirst(NameExpr.class, this::alias).isPresent();
    }

    public boolean refers(Expression expression) {
        return alias(expression) || view(expression) != null || aliases.stream()
                .anyMatch(root -> ElementHistory.captures(expression, root));
    }

    public boolean assign(AssignExpr assignment, boolean certain) {
        Expression target = Nodes.unwrap(assignment.getTarget());
        if (target instanceof ArrayAccessExpr cell && alias(cell.getName())) {
            return certain && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                    && cells.replace(StringElements.index(cell.getIndex(), facts), assignment.getValue());
        }
        Node declared = LocalTypes.findDeclaration(target).orElse(null);
        if (aliases.contains(declared)) {
            return false;
        }
        if (!alias(assignment.getValue())) {
            return true;
        }
        if (!certain || !(declared instanceof VariableDeclarator local) || !target.isNameExpr()
                || !(local.getParentNode().orElse(null) instanceof VariableDeclarationExpr)) {
            return false;
        }
        aliases.add(local);
        return true;
    }

    public boolean invoke(MethodCallExpr call, boolean certain) {
        Expression receiver = call.getScope().map(Nodes::unwrap).orElse(null);
        List<Expression> args = call.getArguments();
        String method = call.getNameAsString();
        if (receiver != null && alias(receiver)) {
            if (method.equals("entrySet") && call.getParentNode().orElse(null) instanceof MethodCallExpr iteration
                    && iteration.getNameAsString().equals("forEach") && iteration.getScope().orElse(null) == call) {
                return true;
            }
            return READS.contains(method) || certain && cells.apply(method, args, facts);
        }
        MethodCallExpr view = receiver == null ? null : view(receiver);
        if (view != null) {
            return certain && throughView(view, receiver, method, args);
        }
        boolean passed = args.stream().anyMatch(this::refers);
        boolean captured = receiver != null && aliases.stream().anyMatch(root -> ElementHistory.captures(receiver, root));
        if (!passed && !captured) {
            return true;
        }
        if (!certain) {
            return false;
        }
        if (captured) {
            Expression callback = LocalTypes.initialExpression(receiver);
            if (callback.isMethodReferenceExpr() && alias(callback.asMethodReferenceExpr().getScope())) {
                return method.equals("apply") && cells.apply(callback.asMethodReferenceExpr().getIdentifier(), args, facts);
            }
        }
        if (receiver != null && method.equals("forEach") && args.size() == 1) {
            return forEach(receiver, args.getFirst());
        }
        if (!args.isEmpty() && (alias(args.getFirst()) || directArrayView(args.getFirst()))) {
            if (method.equals("asList") && LibrarySymbols.on(call, "java.util.Arrays")) {
                return true;
            }
            if (LibrarySymbols.on(call, "java.util.Collections") || LibrarySymbols.on(call, "java.util.Arrays")) {
                return cells.bulk(method, args, facts);
            }
        }
        ContainerEffects effects = ContainerEffects.of(call);
        return effects != null && effects.apply(cells, this::alias, facts);
    }

    public boolean directArrayView(Expression value) {
        MethodCallExpr projection = view(value);
        return projection != null && projection.getNameAsString().equals("asList")
                && projection.getArguments().size() == 1 && alias(projection.getArgument(0));
    }

    public boolean forEach(Expression source, Expression callback) {
        List<Expression> items = ContainerCells.list(source);
        if (items == null || items.size() != 1 || !(LocalTypes.initialExpression(callback) instanceof LambdaExpr lambda)) {
            return false;
        }
        ContainerEffects effects = ContainerEffects.of(lambda.getParameters(), lambda.getBody(), items);
        return effects != null && effects.apply(cells, this::alias, facts);
    }

    public MethodCallExpr view(Expression value) {
        if (LocalTypes.initialExpression(value) instanceof MethodCallExpr call
                && aliases.stream().anyMatch(root -> ElementHistory.viewOf(value, root))) {
            return call;
        }
        return null;
    }

    public boolean throughView(MethodCallExpr view, Expression receiver, String method, List<Expression> args) {
        String kind = view.getNameAsString();
        if (kind.equals("entrySet") && method.equals("forEach") && args.size() == 1) {
            return cells.replaceEntries(EntryUpdates.value(args.getFirst()));
        }
        if (kind.equals("listIterator") && view.getScope().filter(this::alias).isPresent()) {
            return iterator(view, receiver, method, args);
        }
        if (READS.contains(method)) {
            return true;
        }
        if (!method.equals("set") || args.size() != 2) {
            return false;
        }
        ContainerView slice = ContainerView.resolve(receiver, this::alias, cells.size(), facts, 0);
        return slice != null && slice != ContainerView.UNKNOWN
                && cells.replace(slice.address(StringElements.index(args.getFirst(), facts)), args.getLast());
    }

    public boolean iterator(MethodCallExpr view, Expression receiver, String method, List<Expression> args) {
        Node cursor = ElementHistory.stableRoot(receiver);
        if (cursor == null || !view.getArguments().isEmpty()) {
            return false;
        }
        int index = cursors.getOrDefault(cursor, -1);
        if (method.equals("next") && args.isEmpty() && index + 1 < cells.size()) {
            cursors.put(cursor, index + 1);
            return true;
        }
        if (method.equals("hasNext")) {
            return true;
        }
        return method.equals("set") && args.size() == 1 && cells.replace(index, args.getFirst());
    }
}

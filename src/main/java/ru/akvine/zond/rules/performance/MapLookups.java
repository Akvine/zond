package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MapAccess;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.SharedState;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Повторное обращение должно зависеть от проверки и читать ту же запись, пока она ещё актуальна. */
public final class MapLookups {
    private static final Set<String> WRITES = Set.of("put", "putAll", "replace", "replaceAll", "clear", "remove",
            "putIfAbsent", "merge", "compute", "computeIfPresent", "computeIfAbsent", "removeIf", "retainAll", "removeAll");
    private static final Set<String> VIEWS = Set.of("keySet", "entrySet", "values", "iterator");

    private final MethodCallExpr check;
    private final MapAccess map;
    private final Node boundary;
    private final List<MethodCallExpr> writes = new ArrayList<>();

    public MapLookups(MethodCallExpr check) {
        this.check = check;
        this.map = new MapAccess(check);
        this.boundary = SharedState.execution(check);
    }

    public List<MethodCallExpr> repeats() {
        if (boundary == null || ConstantValues.isUnreachable(check, boundary)) {
            return List.of();
        }
        Statement origin = check.findAncestor(Statement.class).orElse(null);
        if (origin == null) {
            return List.of();
        }
        VariableDeclarator flag = check.findAncestor(VariableDeclarator.class)
                .filter(variable -> Nodes.isInside(variable, origin) && !ConstantValues.isReassigned(variable))
                .filter(variable -> variable.getInitializer().filter(this::flagValue).isPresent()).orElse(null);
        if (flag == null) {
            return guarded(origin);
        }
        if (origin.getParentNode().orElse(null) instanceof BlockStmt block) {
            for (NameExpr use : block.findAll(NameExpr.class)) {
                if (!use.getNameAsString().equals(flag.getNameAsString()) || SharedState.execution(use) != boundary
                        || LocalTypes.findDeclaration(use).orElse(null) != flag) {
                    continue;
                }
                Statement guard = use.findAncestor(Statement.class).orElse(null);
                if (guard != null && Evidence.before(check, guard)) {
                    List<MethodCallExpr> repeats = guarded(guard);
                    if (!repeats.isEmpty()) {
                        return repeats;
                    }
                }
            }
        }
        return List.of();
    }

    public boolean flagValue(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        return value == check || Guards.implies(value, true, (part, ignored) -> part == check)
                || value instanceof MethodCallExpr call && call.getNameAsString().equals("equals")
                && call.getArguments().size() == 1 && Nodes.unwrap(call.getArgument(0)) == check
                && call.getScope().filter(scope -> scope.toString().equals("Boolean.TRUE")
                        || scope.toString().equals("Boolean.FALSE")).isPresent();
    }

    public List<MethodCallExpr> guarded(Statement guard) {
        boolean early = guard instanceof IfStmt branch
                && (Guards.alwaysExits(branch.getThenStmt()) || branch.getElseStmt().filter(Guards::alwaysExits).isPresent());
        boolean rejectsExisting = guard instanceof IfStmt branch && Guards.alwaysExits(branch.getThenStmt())
                && implies(branch, true, true);
        Node scope = guard.getParentNode().orElse(null) instanceof BlockStmt block && (early || !Nodes.isInside(check, guard))
                ? block : guard;
        List<MethodCallExpr> later = new ArrayList<>();
        writes.clear();
        for (MethodCallExpr call : scope.findAll(MethodCallExpr.class)) {
            if (call == check || call.getScope().isEmpty() || SharedState.execution(call) != boundary
                    || !Evidence.before(check, call) || ConstantValues.isUnreachable(call, boundary)) {
                continue;
            }
            if (WRITES.contains(call.getNameAsString())) {
                writes.add(call);
            }
            if (!lookup(call) || !map.sameEntry(call)) {
                continue;
            }
            if (!Nodes.isInside(call, guard) && (!early || !Evidence.before(guard, call)
                    || rejectsExisting && call.getNameAsString().equals("put"))) {
                continue;
            }
            if (!changedBefore(call) && !new NullableMapEntries(check, call).distinguishes(guard)) {
                later.add(call);
            }
        }
        return later;
    }

    public boolean implies(IfStmt branch, boolean truth, boolean present) {
        return Guards.implies(branch.getCondition(), truth,
                (part, state) -> state == present && LocalTypes.initialExpression(part) == check);
    }

    public boolean ifAbsent(MethodCallExpr action) {
        for (Node node = action; node != null && node != boundary; node = node.getParentNode().orElse(null)) {
            if (node instanceof IfStmt branch && !Nodes.isInside(action, branch.getCondition())
                    && implies(branch, Nodes.isInside(action, branch.getThenStmt()), false)) {
                return true;
            }
        }
        return false;
    }

    public boolean changedBefore(MethodCallExpr use) {
        for (MethodCallExpr write : writes) {
            if (write == use || !Evidence.before(write, use)) {
                continue;
            }
            Expression scope = Nodes.unwrap(write.getScope().orElseThrow());
            for (int step = 0; step < 4; step++) {
                if (map.same(check.getScope().orElseThrow(), scope)) {
                    return true;
                }
                if (!(LocalTypes.initialExpression(scope) instanceof MethodCallExpr view)
                        || !VIEWS.contains(view.getNameAsString()) || view.getScope().isEmpty()) {
                    break;
                }
                scope = Nodes.unwrap(view.getScope().orElseThrow());
            }
        }
        return false;
    }

    public static boolean lookup(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "get", "remove" -> call.getArguments().size() == 1;
            case "getOrDefault", "put" -> call.getArguments().size() == 2;
            default -> false;
        };
    }
}

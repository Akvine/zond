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
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.SharedState;

import java.util.ArrayList;
import java.util.List;

/** Повторное обращение должно зависеть от проверки и читать ту же запись, пока она ещё актуальна. */
public final class MapLookups {
    private final MethodCallExpr check;
    private final MapProbe map;
    private final Node boundary;

    public MapLookups(MethodCallExpr check) {
        this.check = check;
        this.map = new MapProbe(check);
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
                if (SharedState.execution(use) != boundary
                        || LocalTypes.findDeclaration(use).orElse(null) != flag
                        && LocalTypes.initialExpression(use) != check) {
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
        for (MethodCallExpr call : scope.findAll(MethodCallExpr.class)) {
            if (call == check || call.getScope().isEmpty() || SharedState.execution(call) != boundary
                    || !Evidence.before(check, call) || ConstantValues.isUnreachable(call, boundary)) {
                continue;
            }
            if (!lookup(call) || !map.sameEntry(call)) {
                continue;
            }
            if (!Nodes.isInside(call, guard) && (!early || !Evidence.before(guard, call)
                    || rejectsExisting && call.getNameAsString().equals("put"))) {
                continue;
            }
            if (!map.changedBefore(call) && !new NullableMapEntries(check, call).distinguishes(guard)) {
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

    public static boolean lookup(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "get", "remove" -> call.getArguments().size() == 1;
            case "getOrDefault", "put" -> call.getArguments().size() == 2;
            default -> false;
        };
    }
}

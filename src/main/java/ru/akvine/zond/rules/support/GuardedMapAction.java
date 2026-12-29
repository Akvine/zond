package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.Optional;

/** Одна проверка через containsKey или get и зависящая от неё запись. */
public final class GuardedMapAction {
    private final MethodCallExpr read;
    private final MapAccess map;
    private final MapWriters writers;

    public GuardedMapAction(MethodCallExpr read, MapWriters writers) {
        this.read = read;
        this.writers = writers;
        this.map = new MapAccess(read);
    }

    public static boolean concurrentRead(MethodCallExpr read) {
        if (read.getArguments().size() != 1 || read.getScope().isEmpty()
                || !Evidence.named(read, "containsKey", "get")) {
            return false;
        }
        Expression scope = read.getScope().orElseThrow();
        return CollectionKinds.isConcurrentMap(LocalTypes.aliasReference(scope))
                && !SharedState.confined(scope);
    }

    public Optional<MapWriters.Conflict> find(IfStmt branch) {
        Node boundary = SharedState.execution(read);
        if (boundary != SharedState.execution(branch) || ConstantValues.isUnreachable(read, boundary)) {
            return Optional.empty();
        }
        for (MethodCallExpr action : branch.findAll(MethodCallExpr.class)) {
            if (!Nodes.isInside(action, branch.getCondition()) && matches(action)
                    && checks(branch, Nodes.isInside(action, branch.getThenStmt())) && !refreshed(branch, action)) {
                Optional<MapWriters.Conflict> conflict = writers.race(read, action);
                if (conflict.isPresent()) {
                    return conflict;
                }
            }
        }
        if (!(branch.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return Optional.empty();
        }
        boolean thenExits = Guards.alwaysExits(branch.getThenStmt());
        boolean elseExits = branch.getElseStmt().filter(Guards::alwaysExits).isPresent();
        if (thenExits == elseExits || !checks(branch, !thenExits)) {
            return Optional.empty();
        }
        boolean after = false;
        for (Statement statement : block.getStatements()) {
            if (after) {
                MethodCallExpr next = statement.findFirst(MethodCallExpr.class, this::matches).orElse(null);
                if (next != null) {
                    return refreshed(statement, next) ? Optional.empty() : writers.race(read, next);
                }
                if (Guards.alwaysExits(statement) || statement.findFirst(MethodCallExpr.class,
                        call -> call.getScope().filter(scope -> map.same(scope, read.getScope().orElseThrow())).isPresent())
                        .isPresent()) {
                    break;
                }
            }
            if (statement == branch) {
                after = true;
            }
        }
        return Optional.empty();
    }

    /** Проверку внутри критического участка разбираем по второму чтению, если именно оно управляет записью. */
    public boolean refreshed(Node scope, MethodCallExpr action) {
        for (Node node = action; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof IfStmt branch && !Nodes.isInside(action, branch.getCondition())
                    && refreshedBy(branch, Nodes.isInside(action, branch.getThenStmt()))) {
                return true;
            }
            if (node == scope) {
                break;
            }
            if (node instanceof Statement && node.getParentNode().orElse(null) instanceof BlockStmt block) {
                for (Statement earlier : block.getStatements()) {
                    if (earlier == node) {
                        break;
                    }
                    if (earlier instanceof IfStmt guard && Evidence.before(read, guard)) {
                        boolean exits = Guards.alwaysExits(guard.getThenStmt());
                        if (exits != guard.getElseStmt().filter(Guards::alwaysExits).isPresent()
                                && refreshedBy(guard, !exits)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    public boolean refreshedBy(IfStmt branch, boolean truth) {
        for (Expression expression : branch.getCondition().findAll(Expression.class)) {
            Expression value = map.source(expression);
            if (value instanceof MethodCallExpr call && laterCheck(call, branch, truth)) {
                return true;
            }
            if (value != expression && expression.isNameExpr()
                    && value.findFirst(MethodCallExpr.class, next -> laterCheck(next, branch, truth)).isPresent()) {
                return true;
            }
        }
        return false;
    }

    public boolean laterCheck(MethodCallExpr next, IfStmt branch, boolean truth) {
        return next != read && next.getArguments().size() == 1 && Evidence.named(next, "get", "containsKey")
                && Evidence.before(read, next) && map.sameEntry(next)
                && new GuardedMapAction(next, writers).checks(branch, truth);
    }

    public boolean checks(IfStmt branch, boolean truth) {
        Expression condition = Nodes.unwrap(branch.getCondition());
        if (Guards.implies(condition, truth, (expression, ignored) -> checks(expression))) {
            return true;
        }
        // current == null || current.end().isBefore(next.end()) также использует тот же снимок.
        return condition instanceof BinaryExpr binary
                && (truth && binary.getOperator() == BinaryExpr.Operator.OR
                || !truth && binary.getOperator() == BinaryExpr.Operator.AND)
                && checks(Nodes.unwrap(binary.getLeft()))
                && binary.getRight().findFirst(NameExpr.class, name -> map.source(name) == read).isPresent();
    }

    public boolean checks(Expression expression) {
        Expression current = Nodes.unwrap(expression);
        Expression value = map.source(current);
        if (value != current && (Guards.implies(value, true, (part, ignored) -> direct(part))
                || Guards.implies(value, false, (part, ignored) -> direct(part)))) {
            return true;
        }
        return direct(current);
    }

    public boolean direct(Expression expression) {
        if (read.getNameAsString().equals("containsKey")) {
            return map.source(expression) == read;
        }
        return MapNullChecks.whenNull(expression, operand -> map.source(operand) == read) != null;
    }

    public boolean matches(MethodCallExpr action) {
        // remove(k, old) и replace(k, old, next) сопоставляют прежнее значение в той же атомарной операции.
        boolean write = switch (action.getNameAsString()) {
            case "put", "replace" -> action.getArguments().size() == 2;
            case "remove" -> action.getArguments().size() == 1;
            default -> false;
        };
        return write && map.sameEntry(action) && Evidence.before(read, action)
                && !ConstantValues.isUnreachable(action, SharedState.execution(read));
    }
}

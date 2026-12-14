package ru.akvine.zond.rules.resources;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import ru.akvine.zond.rules.support.ControlFlow;
import ru.akvine.zond.rules.support.ControlFlow.Block;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** Пока ресурс принадлежит методу, по каждому пути отслеживаем все локальные ссылки на него. */
final class ResourcePaths {
    private static final int MAX_STATES = 1024;
    private static final int MAX_ALIASES = 8;

    private record Cursor(Block block, Set<String> aliases) {}

    /** Пустой ответ означает, что требуется обычный обход дерева. */
    public static Optional<Boolean> leaks(
            ControlFlow graph,
            VariableDeclarator opened,
            String name,
            BiPredicate<MethodCallExpr, NameExpr> transfers) {
        if (!graph.complete()) {
            return Optional.empty();
        }
        List<Block> starts = opened == null ? List.of(graph.entry()) : graph.blocks(opened);
        if (starts.isEmpty()) {
            return Optional.empty();
        }
        ArrayDeque<ResourcePaths.Cursor> queue = new ArrayDeque<Cursor>();
        HashSet<ResourcePaths.Cursor> seen = new HashSet<Cursor>();
        for (Block start : starts) {
            for (Block next : start.next()) {
                queue.add(new Cursor(next, Set.of(name)));
            }
        }
        while (!queue.isEmpty()) {
            Cursor cursor = queue.removeFirst();
            if (!seen.add(cursor)) {
                continue;
            }
            if (seen.size() > MAX_STATES) {
                return Optional.empty();
            }
            Block b = cursor.block;
            if (b == graph.exit()) {
                return Optional.of(true);
            }
            Set<String> live = new HashSet<>(cursor.aliases);
            Node node = b.node();
            if (node != null && consumes(node, live, transfers)) {
                continue;
            }
            if (live.isEmpty()) {
                return Optional.of(true);
            }
            if (live.size() > MAX_ALIASES) {
                return Optional.empty();
            }
            for (Block next : successors(b, live)) {
                queue.add(new Cursor(next, Set.copyOf(live)));
            }
        }
        return Optional.of(false);
    }

    private static List<Block> successors(Block b, Set<String> live) {
        // На интересующем нас пути объект существует: if (stream != null) stream.close().
        if (b.next().size() == 2
                && b.node() instanceof BinaryExpr test
                && test.getParentNode().orElse(null) instanceof IfStmt) {
            Expression other = test.getLeft().isNullLiteralExpr()
                    ? test.getRight()
                    : test.getRight().isNullLiteralExpr() ? test.getLeft() : null;
            if (other != null && aliases(other, live)) {
                if (test.getOperator() == BinaryExpr.Operator.NOT_EQUALS) {
                    return List.of(b.next().getFirst());
                }
                if (test.getOperator() == BinaryExpr.Operator.EQUALS) {
                    return List.of(b.next().getLast());
                }
            }
        }
        return b.next();
    }

    private static boolean aliases(Expression e, Set<String> live) {
        return Nodes.unwrap(e) instanceof NameExpr n && live.contains(n.getNameAsString());
    }

    private static boolean consumes(Node node, Set<String> live, BiPredicate<MethodCallExpr, NameExpr> transfers) {
        if (node instanceof VariableDeclarationExpr declaration) {
            for (VariableDeclarator v : declaration.getVariables()) {
                Expression value = v.getInitializer().orElse(null);
                if (value != null && aliases(value, live)) {
                    if (node.getParentNode().orElse(null) instanceof TryStmt) {
                        return true;
                    }
                    live.add(v.getNameAsString());
                } else {
                    if (value != null && uses(value, live, transfers)) {
                        return true;
                    }
                    live.remove(v.getNameAsString());
                }
            }
            return false;
        }
        if (node instanceof AssignExpr assignment && assignment.getTarget() instanceof NameExpr target) {
            Expression value = assignment.getValue();
            if (aliases(value, live)) {
                Node decl = LocalTypes.findDeclaration(target).orElse(null);
                if (!(decl instanceof VariableDeclarator variable)
                        || variable.getParentNode().orElse(null) instanceof FieldDeclaration) {
                    return true;
                }
                live.add(target.getNameAsString());
            } else {
                if (uses(value, live, transfers)) {
                    return true;
                }
                live.remove(target.getNameAsString());
            }
            return false;
        }
        return uses(node, live, transfers);
    }

    private static boolean uses(Node node, Set<String> live, BiPredicate<MethodCallExpr, NameExpr> transfers) {
        for (NameExpr use : node.findAll(NameExpr.class)) {
            if (!live.contains(use.getNameAsString())) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof MethodCallExpr call) {
                if (call.getScope().orElse(null) == use) {
                    if (call.getNameAsString().equals("close")
                            && call.getArguments().isEmpty()) {
                        return true;
                    }
                } else if (transfers.test(call, use)) {
                    return true;
                }
            } else if (!(parent instanceof BinaryExpr || parent instanceof InstanceOfExpr)) {
                // Возврат, try (r), обёртка, передача в поле или неизвестному владельцу.
                return true;
            }
        }
        return false;
    }
}

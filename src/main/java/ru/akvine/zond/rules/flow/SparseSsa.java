package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.ControlFlow;
import ru.akvine.zond.rules.support.ControlFlow.Block;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Строит версии по запросу только для переменных, участвующих в ограничениях. */
final class SparseSsa {
    private final ControlFlow graph;
    private final Map<Block, Map<String, Version>> inputs = new HashMap<>();

    SparseSsa(BlockStmt body) {
        graph = new ControlFlow(body);
    }

    private record Version(Set<Block> definitions) {
        // На слиянии разных определений нужна φ-версия, подставлять любое из них нельзя.
        Block unique() { return definitions.size() == 1 ? definitions.iterator().next() : null; }
    }

    private Version incoming(Block use, String name) {
        return inputs.computeIfAbsent(use, ignored -> new HashMap<>()).computeIfAbsent(name, n -> {
            Set<Block> definitions = new HashSet<>();
            Set<Block> seen = new HashSet<>();
            var queue = new ArrayDeque<>(use.previous());
            while (!queue.isEmpty()) {
                Block b = queue.removeFirst();
                if (!seen.add(b)) continue;
                if (b == graph.entry() || writes(b.node(), n)) definitions.add(b);
                else queue.addAll(b.previous());
            }
            return new Version(definitions);
        });
    }

    private boolean writes(Node node, String name) {
        if (node == null) return false;
        return node.findFirst(VariableDeclarator.class, v -> name.equals(v.getNameAsString())).isPresent()
                || node.findFirst(AssignExpr.class, a -> local(a.getTarget(), name)).isPresent()
                || node.findFirst(UnaryExpr.class, u -> switch (u.getOperator()) {
                    case POSTFIX_INCREMENT, POSTFIX_DECREMENT, PREFIX_INCREMENT, PREFIX_DECREMENT ->
                            local(u.getExpression(), name);
                    default -> false;
                }).isPresent();
    }

    private boolean local(Expression expr, String name) {
        return Nodes.unwrap(expr) instanceof NameExpr n && name.equals(n.getNameAsString());
    }

    Expression initializer(NameExpr read, Set<String> locals) {
        if (!graph.complete() || graph.blocks(read).size() != 1
                || read.findAncestor(LambdaExpr.class).isPresent()) return null;
        String name = read.getNameAsString();
        Block use = graph.blocks(read).getFirst();
        if (writes(use.node(), name)) return null;
        Block def = incoming(use, name).unique();
        if (def == null || def == graph.entry()) return null;
        Expression expr;
        if (def.node() instanceof VariableDeclarationExpr v && v.getVariables().size() == 1)
            expr = v.getVariable(0).getInitializer().orElse(null);
        else if (def.node() instanceof AssignExpr a && a.getOperator() == AssignExpr.Operator.ASSIGN
                && local(a.getTarget(), name)) expr = a.getValue();
        else return null;
        if (expr == null || !(Nodes.unwrap(expr) instanceof BinaryExpr)
                || expr.findFirst(FieldAccessExpr.class).isPresent()) return null;
        for (NameExpr input : expr.findAll(NameExpr.class)) {
            String source = input.getNameAsString();
            if (!locals.contains(source) || source.equals(name) || writes(use.node(), source)) return null;
            Block original = incoming(def, source).unique();
            if (original == null || original != incoming(use, source).unique()) return null;
            // При неявном исключении часть записей внутри try могла уже выполниться.
            if (use.node().findAncestor(com.github.javaparser.ast.stmt.CatchClause.class).isPresent()
                    || def.node().findAncestor(TryStmt.class).isPresent()) return null;
        }
        return Nodes.unwrap(expr);
    }
}

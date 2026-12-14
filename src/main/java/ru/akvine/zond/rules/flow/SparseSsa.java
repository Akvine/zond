package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import ru.akvine.zond.rules.support.ControlFlow.Block;
import ru.akvine.zond.rules.support.MethodIR;
import ru.akvine.zond.rules.support.MethodIR.Phi;

/** Восстанавливаем только определения, влияющие на текущую проверку. */
final class SparseSsa {
    private final MethodIR ir;

    public SparseSsa(BlockStmt body) {
        ir = MethodIR.of(body);
    }

    private Expression initializer(Block use, String name, Set<String> locals) {
        if (use == null
                || ir.writes(use, name)
                || use.node().findAncestor(CatchClause.class).isPresent()
                || use.node().findAncestor(LambdaExpr.class).isPresent()) {
            return null;
        }
        Phi phi = ir.incoming(use, name);
        Expression common = null;
        for (Block def : phi.inputs()) {
            Expression expr = MethodIR.value(def, name);
            if (!(expr instanceof BinaryExpr || expr instanceof NameExpr)
                    || def.node().findAncestor(TryStmt.class).isPresent()
                    || expr.findFirst(FieldAccessExpr.class).isPresent()
                    || expr.findFirst(MethodCallExpr.class).isPresent()
                    || expr.findFirst(
                                    UnaryExpr.class, u -> u.getOperator().name().contains("CREMENT"))
                            .isPresent()
                    || expr.findFirst(AssignExpr.class).isPresent()) {
                return null;
            }
            if (common != null && !common.equals(expr)) {
                return null;
            }
            for (NameExpr input : expr.findAll(NameExpr.class)) {
                String source = input.getNameAsString();
                if (!locals.contains(source) || source.equals(name) || ir.writes(use, source)) {
                    return null;
                }
                Block original = ir.incoming(def, source).unique();
                if (original == null || original != ir.incoming(use, source).unique()) {
                    return null;
                }
            }
            common = expr;
        }
        return common;
    }

    public boolean refine(NameExpr read, IntegralRange result, FlowState state, Map<String, String> locals) {
        Block use = ir.unique(read);
        String name = read.getNameAsString();
        Set<String> slice = new HashSet<>();
        while (slice.size() < 12 && slice.add(name)) {
            if (!Set.of("int", "long").contains(locals.getOrDefault(name, ""))) {
                break;
            }
            Expression expr = initializer(use, name, locals.keySet());
            if (expr == null) {
                break;
            }
            if (expr instanceof BinaryExpr b
                    && b.getOperator() == BinaryExpr.Operator.MULTIPLY
                    && !ProductBounds.refine(b, result, state)) {
                return false;
            }
            AffineConstraint edge = AffineConstraint.parse(expr, state);
            if (edge == null || edge.wide() && "int".equals(locals.get(name))) {
                break;
            }
            if (!edge.refine(result, state)) {
                return false;
            }
            name = edge.variable();
            result = state.get(name).range();
        }
        return true;
    }
}

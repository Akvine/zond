package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.Nodes;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import static com.github.javaparser.ast.expr.BinaryExpr.Operator.*;
import static ru.akvine.zond.rules.flow.SmtFormula.*;

/** Индукция по единственному безусловному обновлению счётчика. Границы считаются без переполнения. */
record LoopInvariant(String counter, long first, long step, IntegralRange head, Long last, String bound) {
    static LoopInvariant infer(Expression guard, Statement body, List<Expression> updates, FlowState before,
                               Map<String, String> types) {
        if (guard == null || !(Nodes.unwrap(guard) instanceof BinaryExpr test)
                || !test.getLeft().isNameExpr() || updates.size() > 1) return null;
        String name = test.getLeft().asNameExpr().getNameAsString();
        String type = types.get(name);
        if (!"int".equals(type) && !"long".equals(type)) return null;
        FlowValue initial = before.get(name);
        if (initial == null || !initial.isConstant()) return null;
        Expression update;
        if (!updates.isEmpty()) update = updates.getFirst();
        else {
            if (!body.findAll(ContinueStmt.class).isEmpty()) return null;
            Statement tail = body;
            if (body.isBlockStmt() && !body.asBlockStmt().getStatements().isEmpty())
                tail = body.asBlockStmt().getStatements().getLast().orElseThrow();
            if (!tail.isExpressionStmt()) return null;
            update = tail.asExpressionStmt().getExpression();
        }
        long step = stride(update, name);
        if (step == 0 || step == Long.MIN_VALUE || !"long".equals(type) && Math.abs(step) > Integer.MAX_VALUE
                || changes(body, name, update)) return null;
        var op = test.getOperator();
        boolean up = step > 0;
        if (up ? op != LESS && op != LESS_EQUALS : op != GREATER && op != GREATER_EQUALS) return null;
        boolean strict = op == LESS || op == GREATER;
        Expression limit = Nodes.unwrap(test.getRight());
        String bound = limit.isNameExpr() ? limit.asNameExpr().getNameAsString() : null;
        FlowValue end;
        if (bound != null) {
            if (bound.equals(name) || !type.equals(types.get(bound)) || changes(body, bound, null)) return null;
            end = before.get(bound);
        } else {
            Long literal = literal(limit);
            if (literal == null) return null;
            end = FlowValue.number(IntegralRange.constant(literal, true));
        }
        if (end == null || !end.numeric()) return null;
        long start = initial.min();
        IntegralRange domain = IntegralRange.type(type);
        if (!end.isConstant()) {
            if (!strict || Math.abs(step) != 1 || (up ? start > end.min() : start < end.max())) return null;
            return new LoopInvariant(name, start, step, IntegralRange.of(up ? start : end.min(),
                    up ? end.max() : start, domain.wide()), null, bound);
        }
        BigInteger a = BigInteger.valueOf(start), b = BigInteger.valueOf(end.min());
        BigInteger distance = up ? b.subtract(a) : a.subtract(b);
        BigInteger stride = BigInteger.valueOf(Math.abs(step));
        BigInteger count = distance.add(stride).subtract(strict ? BigInteger.ONE : BigInteger.ZERO)
                .max(BigInteger.ZERO).divide(stride);
        BigInteger exit = a.add(count.multiply(BigInteger.valueOf(step)));
        if (exit.bitLength() > (domain.wide() ? 63 : 31)) return null;
        long last = exit.longValueExact();
        return new LoopInvariant(name, start, step, IntegralRange.of(Math.min(start, last),
                Math.max(start, last), domain.wide()), last, null);
    }

    private static boolean changes(Statement body, String name, Expression allowed) {
        for (AssignExpr assign : body.findAll(AssignExpr.class))
            if (assign != allowed && Nodes.unwrap(assign.getTarget()).toString().equals(name)) return true;
        for (UnaryExpr unary : body.findAll(UnaryExpr.class))
            if (unary != allowed && (unary.getOperator().isPostfix() || unary.getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT
                    || unary.getOperator() == UnaryExpr.Operator.PREFIX_DECREMENT)
                    && Nodes.unwrap(unary.getExpression()).toString().equals(name)) return true;
        return false;
    }

    private static Long literal(Expression expression) {
        if (expression.isIntegerLiteralExpr()) return expression.asIntegerLiteralExpr().asNumber().longValue();
        if (expression.isLongLiteralExpr()) return expression.asLongLiteralExpr().asNumber().longValue();
        return null;
    }

    private static long stride(Expression update, String name) {
        if (update instanceof UnaryExpr u && u.getExpression().toString().equals(name)) {
            return switch (u.getOperator()) {
                case PREFIX_INCREMENT, POSTFIX_INCREMENT -> 1;
                case PREFIX_DECREMENT, POSTFIX_DECREMENT -> -1;
                default -> 0;
            };
        }
        if (update instanceof AssignExpr a && a.getTarget().toString().equals(name)) {
            Long amount = literal(a.getValue());
            if (amount == null) return 0;
            return switch (a.getOperator()) {
                case PLUS -> amount;
                case MINUS -> -amount;
                default -> 0;
            };
        }
        return 0;
    }

    void apply(FlowState state, boolean naturalExit, boolean symbolic) {
        if (state == null) return;
        FlowValue current = state.get(counter);
        if (current == null || !current.numeric()) return;
        IntegralRange allowed = naturalExit && last != null ? IntegralRange.constant(last, head.wide()) : head;
        IntegralRange range = current.range().intersect(allowed);
        if (range == null) return;
        state.refine(counter, current.withRange(range));
        Kind kind = head.wide() ? Kind.LONG : Kind.INT;
        Input input = new Input(counter, kind);
        if (bound != null) {
            var relation = naturalExit ? EQUALS : step > 0 ? LESS_EQUALS : GREATER_EQUALS;
            state.paths.assume(counter, relation, bound);
            if (symbolic) state.smt = state.smt.assume(SymbolicSummary.fact(
                    new Comparison(input, relation, new Input(bound, kind))));
        } else if (symbolic && !naturalExit && Math.abs(step) > 1 && last != null
                && BigInteger.valueOf(last).subtract(BigInteger.valueOf(first)).abs().bitLength() <= (head.wide() ? 63 : 31)) {
            Term difference = new Operation(input, MINUS, new Literal(first, head.wide()));
            Term mod = new Operation(difference, REMAINDER, new Literal(Math.abs(step), head.wide()));
            state.smt = state.smt.assume(SymbolicSummary.fact(new Comparison(mod, EQUALS, new Literal(0, head.wide()))));
        }
    }
}

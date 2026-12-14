package ru.akvine.zond.rules.flow;

import static com.github.javaparser.ast.expr.BinaryExpr.Operator.*;
import static ru.akvine.zond.rules.flow.SmtFormula.*;

import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BinaryExpr.Operator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.Statement;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** Индукция по единственному безусловному обновлению счётчика. Границы считаются без переполнения. */
record LoopInvariant(String counter, long first, long step, IntegralRange head, Long last, String bound) {
    public static java.util.NavigableSet<Long> thresholds(Statement loop) {
        TreeSet<Long> result = new java.util.TreeSet<Long>();
        Expression condition = loop.isForStmt()
                ? loop.asForStmt().getCompare().orElse(null)
                : loop.isWhileStmt()
                        ? loop.asWhileStmt().getCondition()
                        : loop.isDoStmt() ? loop.asDoStmt().getCondition() : null;
        if (condition != null) {
            for (Expression n : condition.findAll(Expression.class)) {
                Long value = literal(n);
                if (value == null) {
                    continue;
                }
                result.add(value);
                if (value < Long.MAX_VALUE) {
                    result.add(value + 1);
                }
                if (value > Long.MIN_VALUE) {
                    result.add(value - 1);
                }
                if (result.size() >= 12) {
                    break;
                }
            }
        }
        return result;
    }

    public record Accumulator(String name, long value, boolean wide, Statement site) {
        public void apply(FlowState exit) {
            exit.assign(
                    name,
                    FlowValue.number(IntegralRange.constant(value, wide)).withReason("сумма по итерациям цикла", site));
            exit.versions.define(name, new Literal(value, wide));
        }
    }

    // Арифметическая прогрессия. Приведение к разрядности аккумулятора моделирует переполнение Java.
    public Accumulator accelerate(
            Statement body, List<Expression> updates, FlowState before, Map<String, String> types) {
        if (last == null || updates.size() != 1) {
            return null;
        }
        Statement action = body;
        if (body.isBlockStmt() && body.asBlockStmt().getStatements().size() == 1) {
            action = body.asBlockStmt().getStatement(0);
        }
        if (!action.isExpressionStmt()
                || !(action.asExpressionStmt().getExpression() instanceof AssignExpr add)
                || !(add.getTarget() instanceof com.github.javaparser.ast.expr.NameExpr target)
                || add.getOperator() != AssignExpr.Operator.PLUS && add.getOperator() != AssignExpr.Operator.MINUS) {
            return null;
        }
        String name = target.getNameAsString();
        FlowValue initial = before.get(name);
        if (name.equals(counter)
                || initial == null
                || !initial.isConstant()
                || !("int".equals(types.get(name)) || "long".equals(types.get(name)))) {
            return null;
        }
        BigInteger count =
                BigInteger.valueOf(last).subtract(BigInteger.valueOf(first)).divide(BigInteger.valueOf(step));
        Expression term = Nodes.unwrap(add.getValue());
        BigInteger total;
        if (term.isNameExpr() && term.asNameExpr().getNameAsString().equals(counter)) {
            BigInteger pair =
                    BigInteger.valueOf(first).add(BigInteger.valueOf(last)).subtract(BigInteger.valueOf(step));
            total = pair.multiply(count).shiftRight(1);
        } else {
            Long n = literal(term);
            if (n == null) {
                return null;
            }
            total = count.multiply(BigInteger.valueOf(term.isIntegerLiteralExpr() ? (int) (long) n : n));
        }
        if (add.getOperator() == AssignExpr.Operator.MINUS) {
            total = total.negate();
        }
        BigInteger answer = total.add(BigInteger.valueOf(initial.min()));
        boolean wide = types.get(name).equals("long");
        return new Accumulator(name, wide ? answer.longValue() : answer.intValue(), wide, action);
    }

    public static LoopInvariant infer(
            Expression guard, Statement body, List<Expression> updates, FlowState before, Map<String, String> types) {
        if (guard == null
                || !(Nodes.unwrap(guard) instanceof BinaryExpr test)
                || !test.getLeft().isNameExpr()
                || updates.size() > 2) {
            return null;
        }
        String name = test.getLeft().asNameExpr().getNameAsString();
        String type = types.get(name);
        if (!"int".equals(type) && !"long".equals(type)) {
            return null;
        }
        FlowValue initial = before.get(name);
        if (initial == null || !initial.isConstant()) {
            return null;
        }
        Expression update;
        if (!updates.isEmpty()) {
            update = updates.getFirst();
            if (updates.size() == 2
                    && !(updates.get(1) instanceof UnaryExpr u
                            && u.getExpression().isNameExpr()
                            && !u.getExpression().toString().equals(name)
                            && stride(u, u.getExpression().toString()) != 0)) {
                return null;
            }
        } else {
            if (!body.findAll(ContinueStmt.class).isEmpty()) {
                return null;
            }
            Statement tail = body;
            if (body.isBlockStmt() && !body.asBlockStmt().getStatements().isEmpty()) {
                tail = body.asBlockStmt().getStatements().getLast().orElseThrow();
            }
            if (!tail.isExpressionStmt()) {
                return null;
            }
            update = tail.asExpressionStmt().getExpression();
        }
        long step = stride(update, name);
        if (step == 0
                || step == Long.MIN_VALUE
                || !"long".equals(type) && Math.abs(step) > Integer.MAX_VALUE
                || changes(body, name, update)) {
            return null;
        }
        Operator op = test.getOperator();
        boolean up = step > 0;
        if (up ? op != LESS && op != LESS_EQUALS : op != GREATER && op != GREATER_EQUALS) {
            return null;
        }
        boolean strict = op == LESS || op == GREATER;
        Expression limit = Nodes.unwrap(test.getRight());
        String bound = limit.isNameExpr() ? limit.asNameExpr().getNameAsString() : null;
        if (updates.size() == 2
                && updates.get(1).asUnaryExpr().getExpression().toString().equals(bound)) {
            return null;
        }
        FlowValue end;
        if (bound != null) {
            if (bound.equals(name) || !type.equals(types.get(bound)) || changes(body, bound, null)) {
                return null;
            }
            end = before.get(bound);
        } else if (limit.isFieldAccessExpr()
                && limit.asFieldAccessExpr().getNameAsString().equals("length")
                && limit.asFieldAccessExpr().getScope().isNameExpr()) {
            Expression array = limit.asFieldAccessExpr().getScope();
            if (LocalTypes.typeOf(array).filter(t -> t.endsWith("[]")).isEmpty()
                    || before.get(array.toString()) == null
                    || changes(body, array.toString(), null)) {
                return null;
            }
            long length = before.get(array.toString()).length();
            end = length >= 0 ? FlowValue.number(length, length) : FlowValue.number(0, Integer.MAX_VALUE);
            bound = array + ".length";
        } else {
            Long literal = literal(limit);
            if (literal == null) {
                return null;
            }
            end = FlowValue.number(IntegralRange.constant(literal, true));
        }
        if (end == null || !end.numeric()) {
            return null;
        }
        long start = initial.min();
        IntegralRange domain = IntegralRange.type(type);
        if (!end.isConstant()) {
            if (!strict || Math.abs(step) != 1 || (up ? start > end.min() : start < end.max())) {
                return null;
            }
            return new LoopInvariant(
                    name,
                    start,
                    step,
                    IntegralRange.of(up ? start : end.min(), up ? end.max() : start, domain.wide()),
                    null,
                    bound);
        }
        BigInteger a = BigInteger.valueOf(start), b = BigInteger.valueOf(end.min());
        BigInteger distance = up ? b.subtract(a) : a.subtract(b);
        BigInteger stride = BigInteger.valueOf(Math.abs(step));
        BigInteger count = distance.add(stride)
                .subtract(strict ? BigInteger.ONE : BigInteger.ZERO)
                .max(BigInteger.ZERO)
                .divide(stride);
        BigInteger exit = a.add(count.multiply(BigInteger.valueOf(step)));
        if (exit.bitLength() > (domain.wide() ? 63 : 31)) {
            return null;
        }
        long last = exit.longValueExact();
        return new LoopInvariant(
                name,
                start,
                step,
                IntegralRange.of(Math.min(start, last), Math.max(start, last), domain.wide()),
                last,
                null);
    }

    private static boolean changes(Statement body, String name, Expression allowed) {
        for (AssignExpr assign : body.findAll(AssignExpr.class)) {
            if (assign != allowed && Nodes.unwrap(assign.getTarget()).toString().equals(name)) {
                return true;
            }
        }
        for (UnaryExpr unary : body.findAll(UnaryExpr.class)) {
            if (unary != allowed
                    && (unary.getOperator().isPostfix()
                            || unary.getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT
                            || unary.getOperator() == UnaryExpr.Operator.PREFIX_DECREMENT)
                    && Nodes.unwrap(unary.getExpression()).toString().equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static Long literal(Expression expression) {
        if (expression.isIntegerLiteralExpr()) {
            return expression.asIntegerLiteralExpr().asNumber().longValue();
        }
        if (expression.isLongLiteralExpr()) {
            return expression.asLongLiteralExpr().asNumber().longValue();
        }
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
            if (a.getOperator() == AssignExpr.Operator.ASSIGN
                    && Nodes.unwrap(a.getValue()) instanceof BinaryExpr b
                    && (b.getOperator() == PLUS || b.getOperator() == MINUS)) {
                Expression left = Nodes.unwrap(b.getLeft());
                Expression right = Nodes.unwrap(b.getRight());
                Long delta = left.isNameExpr() && left.toString().equals(name)
                        ? literal(right)
                        : b.getOperator() == PLUS
                                        && right.isNameExpr()
                                        && right.toString().equals(name)
                                ? literal(left)
                                : null;
                if (delta == null || delta <= 0) {
                    return 0;
                }
                return b.getOperator() == PLUS ? delta : -delta;
            }
            Long amount = literal(a.getValue());
            if (amount == null) {
                return 0;
            }
            return switch (a.getOperator()) {
                case PLUS -> amount;
                case MINUS -> -amount;
                default -> 0;
            };
        }
        return 0;
    }

    public void companion(
            FlowState before,
            FlowState headState,
            Statement body,
            List<Expression> updates,
            Map<String, String> types) {
        if (updates.size() != 2 || Math.abs(step) != 1) {
            return;
        }
        UnaryExpr update = updates.get(1).asUnaryExpr();
        String other = update.getExpression().asNameExpr().getNameAsString();
        FlowValue initial = before.get(other);
        if (initial == null
                || !initial.isConstant()
                || changes(body, other, null)
                || !types.get(counter).equals(types.get(other))
                || !headState.has(other)) {
            return;
        }
        Kind kind = head.wide() ? Kind.LONG : Kind.INT;
        Term offset = new Operation(new Input(counter, kind), MINUS, new Literal(first, head.wide()));
        Term expected = new Operation(
                new Literal(initial.min(), head.wide()), stride(update, other) == step ? PLUS : MINUS, offset);
        headState.smt =
                headState.smt.assume(SymbolicSummary.fact(new Comparison(new Input(other, kind), EQUALS, expected)));
    }

    // В вершине цикла возможно значение выхода. В теле последнее значение на шаг ближе к первому.
    public void enterBody(FlowState state) {
        if (last == null || first == last) {
            return;
        }
        FlowValue value = state.get(counter);
        if (value == null || !value.numeric()) {
            return;
        }
        long end = last - step;
        IntegralRange interval = IntegralRange.of(Math.min(first, end), Math.max(first, end), head.wide());
        IntegralRange range = value.range().intersect(interval);
        if (range != null) {
            state.refine(counter, value.withRange(range));
        }
    }

    public void apply(FlowState state, boolean naturalExit, boolean symbolic) {
        if (state == null) {
            return;
        }
        FlowValue current = state.get(counter);
        if (current == null || !current.numeric()) {
            return;
        }
        IntegralRange allowed = naturalExit && last != null ? IntegralRange.constant(last, head.wide()) : head;
        IntegralRange range = current.range().intersect(allowed);
        if (range == null) {
            return;
        }
        state.refine(counter, current.withRange(range));
        Kind kind = head.wide() ? Kind.LONG : Kind.INT;
        Input input = new Input(counter, kind);
        if (Math.abs(step) > 1) {
            new Congruence(first, Math.abs(step)).store(counter, state);
        }
        if (bound != null) {
            Operator relation = naturalExit ? EQUALS : step > 0 ? LESS_EQUALS : GREATER_EQUALS;
            state.paths.assume(counter, relation, bound);
            Input limit = bound.endsWith(".length")
                    ? new Input(bound.substring(0, bound.length() - 7), Kind.LENGTH)
                    : new Input(bound, kind);
            if (symbolic) {
                state.smt = state.smt.assume(SymbolicSummary.fact(new Comparison(input, relation, limit)));
            }
        } else if (symbolic
                && !naturalExit
                && Math.abs(step) > 1
                && last != null
                && BigInteger.valueOf(last)
                                .subtract(BigInteger.valueOf(first))
                                .abs()
                                .bitLength()
                        <= (head.wide() ? 63 : 31)) {
            Term difference = new Operation(input, MINUS, new Literal(first, head.wide()));
            Term mod = new Operation(difference, REMAINDER, new Literal(Math.abs(step), head.wide()));
            state.smt =
                    state.smt.assume(SymbolicSummary.fact(new Comparison(mod, EQUALS, new Literal(0, head.wide()))));
        }
    }
}

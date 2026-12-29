package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.AssertStmt;
import ru.akvine.zond.rules.flow.IntegralRange;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.IntWidening;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ShiftBounds;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/** Ограничения на пути к приведению. Проверка нижней границы не доказывает верхнюю и наоборот. */
public final class NarrowingGuards {
    public enum Bound {
        LOWER, UPPER, INT_CAP
    }

    private static final Set<String> LIMIT_TYPES = Set.of("byte", "Byte", "short", "Short", "int", "Integer");
    private static final IntegralRange UNKNOWN = IntegralRange.full(true);
    private final Map<Expression, IntegralRange> bounds = new IdentityHashMap<>();
    private final Expression value;
    private final Expression reference;
    private final NarrowingRanges ranges = new NarrowingRanges();
    private final IntegralRange target;
    private final Node declaration;
    private final JdbcLobLength lob;

    public NarrowingGuards(CastExpr cast) {
        value = Nodes.unwrap(cast.getExpression());
        target = IntegralRange.type(cast.getTypeAsString());
        reference = LocalTypes.aliasReference(value);
        declaration = LocalTypes.findDeclaration(reference).orElse(null);
        lob = JdbcLobLength.of(value);
    }

    public static boolean checked(CastExpr cast) {
        NarrowingGuards guards = new NarrowingGuards(cast);
        boolean integer = cast.getTypeAsString().equals("int");
        if (integer && guards.intCap()) {
            return true;
        }
        if (guards.lob != null) {
            return guards.proven(cast, Bound.UPPER);
        }
        if (guards.declaration == null || guards.declaration.getParentNode().orElse(null) instanceof FieldDeclaration field
                && !field.isFinal()) {
            return false;
        }
        if (!guards.proven(cast, Bound.UPPER)) {
            return false;
        }
        return guards.proven(cast, Bound.LOWER) || integer && guards.proven(cast, Bound.INT_CAP);
    }

    public boolean proven(CastExpr cast, Bound bound) {
        return Guards.isProven(cast, (condition, truth) -> restricts(condition, truth, bound), call -> false);
    }

    public boolean restricts(Expression condition, boolean truth, Bound bound) {
        if (condition instanceof MethodCallExpr check) {
            return truth && check.getArguments().size() == 1 && same(check.getArgument(0))
                    && check.findAncestor(AssertStmt.class).isPresent()
                    && (check.getNameAsString().equals("fitsInInt") || check.getNameAsString().endsWith("IsInt"))
                    && target.max() == Integer.MAX_VALUE;
        }
        if (!(condition instanceof BinaryExpr relation)) {
            return false;
        }
        BinaryExpr.Operator operator = truth ? relation.getOperator() : ShiftBounds.negate(relation.getOperator());
        Expression other;
        if (same(relation.getLeft())) {
            other = Nodes.unwrap(relation.getRight());
        } else if (same(relation.getRight())) {
            other = Nodes.unwrap(relation.getLeft());
            operator = ShiftBounds.reverse(operator);
        } else {
            return false;
        }
        IntegralRange limit = bounds.computeIfAbsent(other, ranges::evaluate);
        IntegralRange remaining = UNKNOWN.restrict(operator, limit);
        if (remaining == null) {
            return true;
        }
        return switch (bound) {
            case LOWER -> remaining.min() >= target.min();
            case UPPER -> remaining.max() <= target.max();
            case INT_CAP -> (operator == BinaryExpr.Operator.LESS || operator == BinaryExpr.Operator.LESS_EQUALS)
                    && intLimit(other);
        };
    }

    public boolean same(Expression candidate) {
        Expression expression = Nodes.unwrap(candidate);
        if (lob != null) {
            return lob.sameRead(expression);
        }
        if (!expression.isNameExpr() && !expression.isFieldAccessExpr()) {
            return false;
        }
        Expression other = LocalTypes.aliasReference(expression);
        if (LocalTypes.findDeclaration(other).orElse(null) != declaration) {
            return false;
        }
        if (!ConstantValues.isReassigned(declaration)) {
            return true;
        }
        Set<Node> before = ranges.writes(other);
        return !before.isEmpty() && before.equals(ranges.writes(reference));
    }

    /** Сохраняет прежнюю оговорку правила для явно заданного верхнего предела размера в int. */
    public boolean intCap() {
        if (!(value instanceof MethodCallExpr call) || !call.getNameAsString().equals("min")
                || call.getArguments().size() != 2 || !LibrarySymbols.on(call, "java.lang.Math")) {
            return false;
        }
        return intLimit(Nodes.unwrap(call.getArgument(0))) || intLimit(Nodes.unwrap(call.getArgument(1)));
    }

    public boolean intLimit(Expression bound) {
        IntegralRange limit = IntWidening.primitiveLimit(bound);
        if (limit != null) {
            return limit.max() == Integer.MAX_VALUE;
        }
        if (!(bound instanceof NameExpr) && !bound.isFieldAccessExpr()) {
            return false;
        }
        return LocalTypes.typeOf(bound).filter(LIMIT_TYPES::contains).isPresent();
    }
}

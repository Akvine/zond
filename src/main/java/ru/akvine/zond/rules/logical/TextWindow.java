package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.Set;

/** Допустимый диапазон длины в единицах UTF-16. Индекс может быть константой или смещением от конца. */
public record TextWindow(long minimum, long maximum) {
    public static final Set<String> POSITIONS = Set.of("charAt", "codePointAt", "codePointBefore", "substring", "subSequence",
            "codePointCount");
    public static final TextWindow ANY = new TextWindow(0, Integer.MAX_VALUE);
    public static final TextWindow NEVER = new TextWindow(1, 0);

    public static TextWindow forCall(MethodCallExpr call) {
        String operation = call.getNameAsString();
        int count = call.getArguments().size();
        if (!POSITIONS.contains(operation) || call.getScope().isEmpty() || count == 0 || count > 2) {
            return ANY;
        }
        Expression text = call.getScope().orElseThrow();
        Position start = Position.of(call.getArgument(0), text);
        boolean before = operation.equals("codePointBefore");
        boolean character = operation.equals("charAt") || operation.equals("codePointAt");
        TextWindow first = start == null ? ANY : start.valid(before ? 1 : 0, character ? 1 : 0);
        if (count == 1 || first.impossible()) {
            return first;
        }
        Position end = Position.of(call.getArgument(1), text);
        if (end == null) {
            return first;
        }
        TextWindow result = first.intersect(end.valid(0, 0));
        return start == null ? result : result.intersect(start.noLaterThan(end));
    }

    public boolean impossible() {
        return minimum > maximum;
    }

    public boolean includes(long length) {
        return minimum <= length && length <= maximum;
    }

    public TextWindow intersect(TextWindow other) {
        return new TextWindow(Math.max(minimum, other.minimum), Math.min(maximum, other.maximum));
    }

    public record Position(boolean relative, long offset) {
        public static Position of(Expression argument, Expression text) {
            Expression value = LocalTypes.initialExpression(argument);
            Long literal = ConstantOperations.number(value);
            if (literal != null) {
                return fits(literal) ? new Position(false, literal) : null;
            }
            if (lengthOf(value, text)) {
                return new Position(true, 0);
            }
            if (!(value instanceof BinaryExpr binary) || binary.getOperator() != BinaryExpr.Operator.PLUS
                    && binary.getOperator() != BinaryExpr.Operator.MINUS) {
                return null;
            }
            boolean add = binary.getOperator() == BinaryExpr.Operator.PLUS;
            Expression amount;
            if (lengthOf(binary.getLeft(), text)) {
                amount = binary.getRight();
            } else if (add && lengthOf(binary.getRight(), text)) {
                amount = binary.getLeft();
            } else {
                return null;
            }
            Long delta = ConstantOperations.number(amount);
            return delta != null && fits(delta) ? new Position(true, add ? delta : -delta) : null;
        }

        public static boolean fits(long value) {
            return value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE;
        }

        public static boolean lengthOf(Expression value, Expression text) {
            return LocalTypes.initialExpression(value) instanceof MethodCallExpr call && call.getNameAsString().equals("length")
                    && call.getArguments().isEmpty() && call.getScope().filter(scope -> TextTransform.same(scope, text)).isPresent();
        }

        public TextWindow valid(int start, int endMargin) {
            if (relative) {
                return offset > -endMargin ? NEVER : new TextWindow(start - offset, Integer.MAX_VALUE);
            }
            return offset < start ? NEVER : new TextWindow(offset + endMargin, Integer.MAX_VALUE);
        }

        public TextWindow noLaterThan(Position end) {
            if (relative == end.relative) {
                return offset <= end.offset ? ANY : NEVER;
            }
            return relative ? new TextWindow(0, end.offset - offset)
                    : new TextWindow(offset - end.offset, Integer.MAX_VALUE);
        }
    }
}

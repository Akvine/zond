package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Set;

/** Верхняя граница числа ключей одного computeIfAbsent. У остатка в Java возможны оба знака. */
public final class KeyCardinality {
    private static final Set<String> INTEGRAL = Set.of("byte", "short", "int", "long", "char",
            "Byte", "Short", "Integer", "Long", "Character");
    private static final int UNKNOWN = -1;

    private KeyCardinality() {
    }

    public static int maximum(Expression key, Node loop) {
        return maximum(key, loop, 0);
    }

    public static int maximum(Expression key, Node loop, int depth) {
        if (depth >= 6) {
            return UNKNOWN;
        }
        Expression value = LocalTypes.initialExpression(key);
        if (IterationMemo.stableKey(value, loop)) {
            return 1;
        }
        if (value.isConditionalExpr()) {
            int yes = maximum(value.asConditionalExpr().getThenExpr(), loop, depth + 1);
            int no = maximum(value.asConditionalExpr().getElseExpr(), loop, depth + 1);
            return yes > 0 && no > 0 ? capped((long) yes + no) : UNKNOWN;
        }
        if (value instanceof MethodCallExpr call && call.getArguments().size() == 2
                && call.getNameAsString().equals("floorMod") && LibrarySymbols.on(call, "java.lang.Math")) {
            return capped(IterationBounds.nonNegative(call.getArgument(1)));
        }
        if (value instanceof BinaryExpr binary) {
            return switch (binary.getOperator()) {
                case LESS, GREATER, LESS_EQUALS, GREATER_EQUALS, EQUALS, NOT_EQUALS, OR, AND -> 2;
                case BINARY_AND -> mask(binary);
                case REMAINDER -> remainder(binary);
                default -> UNKNOWN;
            };
        }
        return LocalTypes.typeOf(value).map(name -> switch (name) {
            case "boolean" -> 2;
            case "Boolean" -> LibraryTypes.compatible(value, name, "java.lang.Boolean") ? 3 : UNKNOWN;
            default -> UNKNOWN;
        }).orElse(UNKNOWN);
    }

    public static int mask(BinaryExpr binary) {
        long mask = IterationBounds.nonNegative(binary.getRight());
        if (mask < 0) {
            mask = IterationBounds.nonNegative(binary.getLeft());
        }
        if (mask < 0 || Long.bitCount(mask) > 30) {
            return UNKNOWN;
        }
        return capped(1L << Long.bitCount(mask));
    }

    public static int remainder(BinaryExpr binary) {
        long divisor = IterationBounds.nonNegative(binary.getRight());
        if (divisor <= 0 || divisor > Integer.MAX_VALUE
                || LocalTypes.typeOf(binary.getLeft()).filter(INTEGRAL::contains).isEmpty()) {
            return UNKNOWN;
        }
        return capped(2 * divisor - 1);
    }

    public static int capped(long amount) {
        return amount > 0 && amount <= Integer.MAX_VALUE ? (int) amount : UNKNOWN;
    }
}

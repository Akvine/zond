package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.ShiftBounds;

import java.util.Set;

/** Частотный массив для ограниченного алфавита и сдвиг индекса относительно начала алфавита. */
public final class CharacterTable {
    private static final Set<String> INDEX_FAILURES = Set.of("ArrayIndexOutOfBoundsException", "IndexOutOfBoundsException",
            "RuntimeException", "Exception", "Throwable");

    private CharacterTable() {
    }

    public static void inspect(Review scan) {
        for (SourceFile source : scan.context().sources()) {
            for (ArrayAccessExpr access : source.nodesOf(ArrayAccessExpr.class)) {
                check(scan, access);
            }
        }
    }

    private static void check(Review scan, ArrayAccessExpr access) {
        Expression index = LocalTypes.initialExpression(access.getIndex());
        long first = 0;
        Expression key = index;
        if (index instanceof BinaryExpr offset && offset.getOperator() == BinaryExpr.Operator.MINUS) {
            Long base = ConstantOperations.number(offset.getRight());
            if (base == null || base < 0 || base > Character.MAX_CODE_POINT) {
                return;
            }
            first = base;
            key = Nodes.unwrap(offset.getLeft());
        }
        if (!(key.isMethodCallExpr() || key.isNameExpr())) {
            return;
        }
        Expression array = LocalTypes.initialExpression(access.getName());
        if (!(array instanceof ArrayCreationExpr creation) || creation.getLevels().size() != 1
                || creation.getLevels().get(0).getDimension().isEmpty()) {
            return;
        }
        Long size = ConstantOperations.number(creation.getLevels().get(0).getDimension().orElseThrow());
        if (size == null || size < 1 || size > Character.MAX_CODE_POINT + 1L) {
            return;
        }
        CharacterValue symbol = CharacterValue.identify(key);
        if (symbol == null || new CharacterBounds(first, first + size - 1).covers(access, symbol)
                || checkedIndex(access, size, first == 0) || CodeContexts.isCaught(access, INDEX_FAILURES)) {
            return;
        }
        scan.reportAt(access, "Таблица длины " + size + " допускает коды от " + first + " до " + (first + size - 1)
                + ". Проверьте алфавит до обращения или считайте вхождения по кодовым точкам через Map");
    }

    private static boolean checkedIndex(ArrayAccessExpr access, long size, boolean nonnegative) {
        return (nonnegative || guarded(access, size, true)) && guarded(access, size, false);
    }

    private static boolean guarded(ArrayAccessExpr access, long length, boolean lower) {
        return Guards.isProven(access, (condition, truth) -> {
            if (!(condition instanceof BinaryExpr test)) {
                return false;
            }
            BinaryExpr.Operator op = truth ? test.getOperator() : ShiftBounds.negate(test.getOperator());
            Expression bound = Nodes.unwrap(test.getRight());
            if (!TextValues.same(test.getLeft(), access.getIndex())) {
                if (!TextValues.same(bound, access.getIndex())) {
                    return false;
                }
                op = ShiftBounds.reverse(op);
                bound = Nodes.unwrap(test.getLeft());
            }
            Long n = ConstantOperations.number(bound);
            if (bound instanceof FieldAccessExpr field && field.getNameAsString().equals("length")
                    && TextValues.same(field.getScope(), access.getName())) {
                n = length;
            }
            if (n == null) {
                return false;
            }
            return switch (op) {
                case LESS -> !lower && n <= length;
                case LESS_EQUALS -> !lower && n < length;
                case GREATER_EQUALS -> lower && n >= 0;
                case GREATER -> lower && n >= -1;
                default -> false;
            };
        }, call -> false);
    }
}

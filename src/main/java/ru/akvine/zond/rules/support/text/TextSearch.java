package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ShiftBounds;

import java.util.Set;
import java.util.function.Predicate;

/** Что известно о строке, когда условие на indexOf или lastIndexOf исключает результат -1. */
public record TextSearch(MethodCallExpr search, long firstPossibleIndex) {
    private static final Set<String> SEARCHES = Set.of("indexOf", "lastIndexOf");
    private static final Set<String> CHAR_CODES = Set.of("byte", "Byte", "short", "Short", "char",
            "Character", "int", "Integer");

    public static boolean isSearch(MethodCallExpr call) {
        return SEARCHES.contains(call.getNameAsString()) && call.getScope().isPresent()
                && !call.getArguments().isEmpty();
    }

    public static TextSearch successful(BinaryExpr comparison, boolean truth) {
        BinaryExpr.Operator operator = truth ? comparison.getOperator() : ShiftBounds.negate(comparison.getOperator());
        if (operator == null) {
            return null;
        }
        TextSearch direct = success(comparison.getLeft(), operator, comparison.getRight());
        return direct != null ? direct : success(comparison.getRight(), ShiftBounds.reverse(operator), comparison.getLeft());
    }

    private static TextSearch success(Expression index, BinaryExpr.Operator operator, Expression other) {
        if (operator == null || !(LocalTypes.initialExpression(index) instanceof MethodCallExpr call) || !isSearch(call)) {
            return null;
        }
        Long limit = ConstantOperations.number(other);
        if (limit == null || limit > Integer.MAX_VALUE || limit < -1) {
            return null;
        }
        long lower = switch (operator) {
            case GREATER -> limit + 1;
            case GREATER_EQUALS, EQUALS -> limit;
            case NOT_EQUALS -> limit == -1 ? 0 : -1;
            default -> -1;
        };
        return lower >= 0 ? new TextSearch(call, lower) : null;
    }

    public boolean covers(Predicate<Expression> receiver, long needed) {
        if (search.getScope().filter(receiver).isEmpty()) {
            return false;
        }
        Expression target = Nodes.unwrap(search.getArgument(0));
        String text = literal(target);
        // Пустая подстрока находится даже в пустой строке. Поиск кодовой точки требует хотя бы один char.
        long width = text != null ? text.length() : LocalTypes.typeOf(target).filter(CHAR_CODES::contains).isPresent() ? 1 : 0;
        return firstPossibleIndex + width >= needed;
    }

    public boolean contains(Expression receiver, char separator) {
        String found = literal(search.getArgument(0));
        return found != null && found.indexOf(separator) >= 0
                && search.getScope().filter(text -> TextValues.preserves(text, receiver, found)).isPresent();
    }

    public static String literal(Expression expression) {
        Object value = ConstantValues.evaluate(Nodes.unwrap(expression)).orElse(null);
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof Long code && code >= 0 && code <= Character.MAX_CODE_POINT) {
            return Character.toString(code.intValue());
        }
        return null;
    }
}

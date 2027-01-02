package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.rules.exceptions.ExceptionCauses.Value;
import ru.akvine.zond.rules.support.CauseOrigins;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Nodes;

import java.util.HashMap;
import java.util.Map;

import static ru.akvine.zond.rules.exceptions.ExceptionCauses.ABSENT;
import static ru.akvine.zond.rules.exceptions.ExceptionCauses.INNER_CAUSE;

/** Состояние ссылок на исключения после успешной проверки. null вместо карты означает недостижимый путь. */
public final class CauseChecks {
    private static final String SPRING_ASSERT = "org.springframework.util.Assert";
    private static final String OBJECTS = "java.util.Objects";
    private static final int MAX_DEPTH = 16;

    private CauseChecks() {
    }

    public static Map<String, Value> afterCall(MethodCallExpr call, Map<String, Value> bindings) {
        if (call.getArguments().isEmpty()) {
            return bindings;
        }
        Expression first = call.getArgument(0);
        return switch (call.getNameAsString()) {
            case "state", "isTrue" -> LibrarySymbols.contract(call, SPRING_ASSERT)
                    ? branch(first, bindings, true) : bindings;
            case "notNull" -> LibrarySymbols.contract(call, SPRING_ASSERT)
                    ? checked(first, bindings, false) : bindings;
            case "requireNonNull" -> LibrarySymbols.qualified(call, OBJECTS)
                    ? checked(first, bindings, false) : bindings;
            default -> bindings;
        };
    }

    public static Map<String, Value> branch(Expression test, Map<String, Value> bindings, boolean truth) {
        return branch(test, bindings, truth, MAX_DEPTH);
    }

    private static Map<String, Value> branch(Expression test, Map<String, Value> bindings, boolean truth, int depth) {
        if (depth <= 0) {
            return bindings;
        }
        Expression condition = Nodes.unwrap(test);
        if (condition instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return branch(unary.getExpression(), bindings, !truth, depth - 1);
        }
        if (truth && condition instanceof InstanceOfExpr type) {
            Map<String, Value> result = checked(type.getExpression(), bindings, false);
            if (result == null || !(type.getPattern().orElse(null) instanceof TypePatternExpr alias)) {
                return result;
            }
            Value value = source(type.getExpression(), result);
            if (value == null) {
                return result;
            }
            Map<String, Value> withAlias = new HashMap<>(result);
            withAlias.put(alias.getNameAsString(), value);
            return Map.copyOf(withAlias);
        }
        if (condition instanceof MethodCallExpr call && call.getArguments().size() == 1
                && (call.getNameAsString().equals("isNull") || call.getNameAsString().equals("nonNull"))
                && LibrarySymbols.qualified(call, OBJECTS)) {
            return checked(call.getArgument(0), bindings, truth == call.getNameAsString().equals("isNull"));
        }
        if (!(condition instanceof BinaryExpr binary)) {
            return bindings;
        }
        BinaryExpr.Operator operator = binary.getOperator();
        // Только для истинного && и ложного || известен результат обеих частей.
        if (truth && operator == BinaryExpr.Operator.AND || !truth && operator == BinaryExpr.Operator.OR) {
            Map<String, Value> left = branch(binary.getLeft(), bindings, truth, depth - 1);
            return left == null ? null : branch(binary.getRight(), left, truth, depth - 1);
        }
        if (operator != BinaryExpr.Operator.EQUALS && operator != BinaryExpr.Operator.NOT_EQUALS) {
            return bindings;
        }
        Expression left = Nodes.unwrap(binary.getLeft());
        Expression right = Nodes.unwrap(binary.getRight());
        if (!left.isNullLiteralExpr() && !right.isNullLiteralExpr()) {
            return bindings;
        }
        return checked(left.isNullLiteralExpr() ? right : left, bindings, truth == (operator == BinaryExpr.Operator.EQUALS));
    }

    private static Value source(Expression input, Map<String, Value> bindings) {
        Expression read = Nodes.unwrap(input);
        if (read.isNameExpr()) {
            return bindings.get(read.asNameExpr().getNameAsString());
        }
        Value owner = owner(read, bindings);
        return owner == null ? null : owner.withoutCause() ? ABSENT : INNER_CAUSE;
    }

    private static Value owner(Expression read, Map<String, Value> bindings) {
        if (!(read instanceof MethodCallExpr call) || !CauseOrigins.readsCause(call)) {
            return null;
        }
        Expression receiver = Nodes.unwrap(call.getScope().orElseThrow());
        Value value = receiver.isNameExpr() ? bindings.get(receiver.asNameExpr().getNameAsString()) : null;
        return value != null && value.saved() ? value : null;
    }

    private static Map<String, Value> checked(Expression input, Map<String, Value> bindings, boolean absent) {
        Expression read = Nodes.unwrap(input);
        Value value = source(read, bindings);
        if (value == ABSENT) {
            return absent ? bindings : null;
        }
        if (value != null && value.optionalCause()) {
            return replace(bindings, value, absent ? ABSENT : INNER_CAUSE);
        }
        Value owner = absent ? owner(read, bindings) : null;
        if (owner == null) {
            return bindings;
        }
        Value withoutCause = new Value(owner.type(), owner.allocation(), true, true, owner.suppressionDisabled());
        return replace(bindings, owner, withoutCause);
    }

    private static Map<String, Value> replace(Map<String, Value> bindings, Value before, Value after) {
        Map<String, Value> updated = new HashMap<>(bindings);
        // Два одинаковых по типу результата разных выражений не обязательно указывают на один объект.
        updated.replaceAll((key, prior) -> prior == before ? after : prior);
        return Map.copyOf(updated);
    }
}

package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.InclusiveArrayBound;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ShiftBounds;

import java.util.Set;

public final class KnownTextLength {
    private static final Set<String> DECIMAL = Set.of("java.lang.Long", "java.lang.Integer", "java.lang.String");

    private static final Set<String> INTEGRAL = Set.of("byte", "Byte", "short", "Short", "int", "Integer", "long", "Long");

    private KnownTextLength() {
    }

    public static boolean sufficient(Expression text, long required) {
        if (required <= 0) {
            return false;
        }
        if (literalLength(text) >= required) {
            return true;
        }
        Expression source = LocalTypes.initialExpression(text);
        if (!(source instanceof MethodCallExpr call)) {
            return false;
        }
        if (call.getNameAsString().equals("substring") && call.getArguments().size() == 2) {
            Long start = ConstantOperations.number(call.getArgument(0));
            Long end = ConstantOperations.number(call.getArgument(1));
            return start != null && end != null && start >= 0 && end <= Integer.MAX_VALUE && end - start >= required;
        }
        if (call.getArguments().size() == 1 && (call.getNameAsString().equals("toString")
                || call.getNameAsString().equals("valueOf"))
                && DECIMAL.stream().anyMatch(type -> MethodCalls.isStaticCallOn(call, type))) {
            return decimal(call, required);
        }
        if (call.getNameAsString().equals("replace") && call.getArguments().size() == 2
                && literal(call.getArgument(0), "-") && literal(call.getArgument(1), "")
                && call.getScope().orElse(null) instanceof MethodCallExpr formatted) {
            return required <= 32 && uuid(formatted);
        }
        return required <= 36 && uuid(call) || builder(call, required);
    }

    private static boolean uuid(MethodCallExpr call) {
        return call.getNameAsString().equals("toString") && call.getArguments().isEmpty()
                && call.getScope().orElse(null) instanceof MethodCallExpr factory
                && factory.getNameAsString().equals("randomUUID") && factory.getArguments().isEmpty()
                && MethodCalls.isStaticCallOn(factory, "java.util.UUID");
    }

    private static boolean decimal(MethodCallExpr format, long required) {
        Expression argument = Nodes.unwrap(format.getArgument(0));
        Node number = LocalTypes.findDeclaration(argument).orElse(null);
        if (!InclusiveArrayBound.stable(number) || required > 20
                || LocalTypes.typeOf(argument).filter(INTEGRAL::contains).isEmpty()) {
            return false;
        }
        // Для отрицательных значений одна позиция приходится на знак. Модуль MIN_VALUE не вычисляем.
        long scale = 1;
        for (int digit = 2; digit < required; digit++) {
            scale *= 10;
        }
        long magnitude = scale;
        return required == 1 || Guards.isProven(format, (test, truth) ->
                test instanceof BinaryExpr comparison && wideEnough(comparison, truth, number, magnitude), call -> false);
    }

    private static boolean wideEnough(BinaryExpr comparison, boolean truth, Node number, long magnitude) {
        BinaryExpr.Operator operator = truth ? comparison.getOperator() : ShiftBounds.negate(comparison.getOperator());
        Expression other = comparison.getRight();
        if (LocalTypes.findDeclaration(Nodes.unwrap(comparison.getLeft())).orElse(null) != number) {
            if (LocalTypes.findDeclaration(Nodes.unwrap(other)).orElse(null) != number) {
                return false;
            }
            operator = ShiftBounds.reverse(operator);
            other = comparison.getLeft();
        }
        Long limit = ConstantOperations.number(other);
        if (limit == null) {
            return false;
        }
        boolean positiveFits = magnitude <= Long.MAX_VALUE / 10;
        return switch (operator) {
            case LESS -> limit <= 1 - magnitude;
            case LESS_EQUALS -> limit <= -magnitude;
            case GREATER -> positiveFits && limit >= magnitude * 10 - 1;
            case GREATER_EQUALS -> positiveFits && limit >= magnitude * 10;
            case EQUALS -> limit <= -magnitude || positiveFits && limit >= magnitude * 10;
            default -> false;
        };
    }

    private static boolean builder(MethodCallExpr call, long required) {
        if (!call.getNameAsString().equals("toString") || !call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return false;
        }
        Expression currentValue = Nodes.unwrap(call.getScope().get());
        long tail = 0;
        while (currentValue instanceof MethodCallExpr append && appending(append)) {
            tail += appendLength(append);
            currentValue = Nodes.unwrap(append.getScope().orElseThrow());
        }
        if (currentValue instanceof ObjectCreationExpr chain) {
            return createsBuilder(chain) && tail + initialLength(chain) >= required;
        }
        if (!(currentValue instanceof NameExpr name)) {
            return false;
        }
        VariableDeclarator builder = LocalTypes.stableLocal(name).orElse(null);
        if (builder == null || !(builder.getInitializer().orElse(null) instanceof ObjectCreationExpr init)
                || !createsBuilder(init)) {
            return false;
        }
        BlockStmt block = builder.findAncestor(BlockStmt.class).orElse(null);
        if (block == null || call.findAncestor(BlockStmt.class).orElse(null) != block) {
            return false;
        }
        long minimum = initialLength(init) + tail;
        for (Statement statement : block.getStatements()) {
            if (Nodes.isInside(call, statement)) {
                return minimum >= required && statement.findAll(NameExpr.class).stream().noneMatch(other ->
                        other != name && LocalTypes.findDeclaration(other).orElse(null) == builder);
            }
            for (NameExpr use : statement.findAll(NameExpr.class)) {
                if (LocalTypes.findDeclaration(use).orElse(null) != builder) {
                    continue;
                }
                Expression current = use;
                long appended = 0;
                while (current.getParentNode().orElse(null) instanceof MethodCallExpr append
                        && append.getScope().orElse(null) == current && appending(append)) {
                    appended += appendLength(append);
                    current = append;
                }
                if (current == use || !(current.getParentNode().orElse(null) instanceof ExpressionStmt)) {
                    return false;
                }
                // Ветка и тело цикла могут не выполниться, поэтому учитываем только безусловные добавления.
                if (current.getParentNode().orElse(null) == statement) {
                    minimum += appended;
                }
            }
        }
        return false;
    }

    private static boolean createsBuilder(ObjectCreationExpr creation) {
        String name = creation.getType().getNameAsString();
        return (name.equals("StringBuilder") || name.equals("StringBuffer"))
                && creation.getAnonymousClassBody().isEmpty()
                && LibraryTypes.isType(creation.getType(), "java.lang." + name);
    }

    private static long initialLength(ObjectCreationExpr creation) {
        return creation.getArguments().size() == 1 ? literalLength(creation.getArgument(0)) : 0;
    }

    private static boolean appending(MethodCallExpr call) {
        return call.getScope().isPresent() && call.getArguments().size() == 1
                && (call.getNameAsString().equals("append") || call.getNameAsString().equals("appendCodePoint"));
    }

    private static long appendLength(MethodCallExpr call) {
        Expression argument = Nodes.unwrap(call.getArgument(0));
        if (call.getNameAsString().equals("appendCodePoint")) {
            Long point = ConstantOperations.number(argument);
            return point != null && point >= 0 && point <= Character.MAX_CODE_POINT
                    ? Character.charCount(point.intValue()) : 1;
        }
        if (argument.isCharLiteralExpr() || argument.isCastExpr() && argument.asCastExpr().getTypeAsString().equals("char")
                || LocalTypes.typeOf(argument).filter("char"::equals).isPresent()) {
            return 1;
        }
        return literalLength(argument);
    }

    private static long literalLength(Expression value) {
        return ConstantValues.evaluate(value).filter(String.class::isInstance)
                .map(String.class::cast).map(String::length).orElse(0);
    }

    private static boolean literal(Expression value, String text) {
        return ConstantValues.evaluate(value).filter(text::equals).isPresent();
    }
}

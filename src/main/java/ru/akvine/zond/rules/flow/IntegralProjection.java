package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;

/** Только операции, сохраняющие конкретное целое значение. Равенства диапазонов для этого недостаточно. */
public final class IntegralProjection {
    private IntegralProjection() {
    }

    public static String symbol(MethodCallExpr call, FlowState state) {
        if (call.getArguments().size() == 2 && Evidence.named(call, "min", "max")
                && (LibrarySymbols.on(call, "java.lang.Math") || LibrarySymbols.on(call, "java.lang.StrictMath"))) {
            return selectedInput(call, state);
        }
        if (!call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return null;
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        if (call.getNameAsString().equals("length") && scope.isNameExpr()
                && LibraryTypes.isType(scope, "java.lang.String")) {
            String name = FlowAccessPaths.key(scope, state);
            return name == null || name.startsWith(FlowAccessPaths.THIS) ? null : name + ".length";
        }
        return component(call, scope, state);
    }

    public static FlowValue value(MethodCallExpr call, List<FlowValue> arguments, FlowState state) {
        String name = call.getNameAsString();
        if (name.equals("length") && arguments.isEmpty() && call.getScope().isPresent()) {
            return substringLength(call.getScope().get());
        }
        if (arguments.size() == 2 && name.equals("compare") && arguments.getFirst().numeric()
                && arguments.getLast().numeric() && equalInput(call, state) != null
                && (LibrarySymbols.on(call, "java.lang.Integer") || LibrarySymbols.on(call, "java.lang.Long"))) {
            return FlowValue.number(0, 0);
        }
        if (arguments.isEmpty() && call.getScope().isPresent()) {
            String original = component(call, Nodes.unwrap(call.getScope().get()), state);
            if (original != null) {
                return state.get(original);
            }
        }
        return null;
    }

    /** min и max сохраняют операнд, когда интервалы или текущая ветка доказывают их порядок. */
    private static String selectedInput(MethodCallExpr call, FlowState state) {
        Expression first = call.getArgument(0);
        Expression second = call.getArgument(1);
        String left = local(first, state);
        String right = local(second, state);
        if (left == null && right == null) {
            return null;
        }
        IntegralRange a = range(first, left, state);
        IntegralRange b = range(second, right, state);
        if (a == null || b == null) {
            return null;
        }
        boolean min = call.getNameAsString().equals("min");
        if (a.max() <= b.min() || !state.paths.allows(left, BinaryExpr.Operator.GREATER, right)) {
            return min ? left : right;
        }
        if (a.min() >= b.max() || !state.paths.allows(left, BinaryExpr.Operator.LESS, right)) {
            return min ? right : left;
        }
        return null;
    }

    private static IntegralRange range(Expression input, String name, FlowState state) {
        if (name != null) {
            return state.get(name).range();
        }
        Object value = ConstantValues.evaluate(input).orElse(null);
        return value instanceof Long limit ? IntegralRange.constant(limit, true) : null;
    }

    private static String local(Expression expression, FlowState state) {
        String key = FlowAccessPaths.key(expression, state);
        return key != null && !key.startsWith(FlowAccessPaths.THIS) && state.get(key).numeric() ? key : null;
    }

    private static String equalInput(MethodCallExpr call, FlowState state) {
        String left = local(call.getArgument(0), state);
        String right = local(call.getArgument(1), state);
        if (left == null || right == null) {
            return null;
        }
        return state.paths.allows(left, BinaryExpr.Operator.NOT_EQUALS, right) ? null : left;
    }

    private static FlowValue substringLength(Expression source) {
        Expression value = LocalTypes.initialExpression(source);
        if (!(value instanceof MethodCallExpr call) || call.getScope().isEmpty() || call.getArguments().size() != 2
                || !Evidence.named(call, "substring", "subSequence")
                || !LibraryTypes.isType(call.getScope().get(), "java.lang.String")) {
            return null;
        }
        Object start = ConstantValues.evaluate(call.getArgument(0)).orElse(null);
        Object end = ConstantValues.evaluate(call.getArgument(1)).orElse(null);
        if (start instanceof Long begin && end instanceof Long limit && begin >= 0 && limit >= begin
                && limit <= Integer.MAX_VALUE) {
            return FlowValue.number(limit - begin, limit - begin).withReason("длина возвращённой подстроки", call);
        }
        return null;
    }

    /** Не прикрепляем значение к компоненту, если конструктор или аксессор может его изменить. */
    private static String component(MethodCallExpr call, Expression scope, FlowState state) {
        if (!scope.isNameExpr() && !scope.isObjectCreationExpr()) {
            return null;
        }
        if (scope.isNameExpr()) {
            String type = state.heap.runtimeType(scope.asNameExpr().getNameAsString());
            if (type == null || !(ProjectDeclarations.of(scope).find(type, scope).orElse(null) instanceof RecordDeclaration)) {
                return null;
            }
        }
        if (!(LocalTypes.initialExpression(scope) instanceof ObjectCreationExpr object)
                || object.getArguments().isEmpty() || object.getAnonymousClassBody().isPresent()
                || !(ProjectDeclarations.of(object).find(object.getType().getNameWithScope(), object)
                .orElse(null) instanceof RecordDeclaration record)
                || !record.getCompactConstructors().isEmpty() || !record.getConstructors().isEmpty()
                || record.getParameters().size() != object.getArguments().size()
                || !record.getMethodsByName(call.getNameAsString()).isEmpty()) {
            return null;
        }
        for (int i = 0; i < record.getParameters().size(); i++) {
            Parameter field = record.getParameter(i);
            if (!field.getNameAsString().equals(call.getNameAsString()) || !field.getType().isPrimitiveType()) {
                continue;
            }
            Expression argument = Nodes.unwrap(object.getArgument(i));
            String key = FlowAccessPaths.key(argument, state);
            if (key == null || key.startsWith(FlowAccessPaths.THIS) || !state.get(key).numeric()) {
                return null;
            }
            Node declared = LocalTypes.findDeclaration(argument).orElse(null);
            if (!(declared instanceof VariableDeclarator || declared instanceof Parameter)
                    || LocalTypes.findDeclaration(call, key).orElse(null) != declared || ConstantValues.isReassigned(declared)
                    || !LocalTypes.declaredType(declared).filter(field.getType().asString()::equals).isPresent()) {
                return null;
            }
            return key;
        }
        return null;
    }
}

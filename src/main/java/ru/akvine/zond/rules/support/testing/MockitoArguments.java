package ru.akvine.zond.rules.support.testing;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Сопоставители регистрируются в Mockito во время вычисления аргументов вызова. */
public final class MockitoArguments {
    private static final Set<String> NULL_MATCHERS = Set.of("any", "anyObject", "anyVararg", "isNull", "argThat",
            "assertArg", "isNotNull", "notNull");
    private static final Set<String> BOXES = Set.of("Integer", "Long", "Float", "Double",
            "Byte", "Short", "Character", "Boolean", "String");

    private MockitoArguments() {
    }

    public static boolean mixed(MethodCallExpr method) {
        if (method.getArguments().size() < 2) {
            return false;
        }
        boolean matcher = false;
        boolean literal = false;
        for (Expression argument : method.getArguments()) {
            Expression value = unwrap(argument);
            if (value instanceof MethodCallExpr call && MockitoSymbols.matcher(call)) {
                matcher = true;
            } else if (ordinary(value)) {
                literal = true;
            }
        }
        return matcher && literal;
    }

    private static boolean ordinary(Expression value) {
        if (value.isLiteralExpr() || value.isClassExpr() || value.isObjectCreationExpr()) {
            return true;
        }
        Expression initial = LocalTypes.initialExpression(value);
        if (initial instanceof MethodCallExpr call && call.getScope().isPresent()
                && (call.getNameAsString().equals("valueOf") || call.getNameAsString().startsWith("parse"))
                && !call.getArguments().isEmpty() && call.getArguments().stream().allMatch(Expression::isLiteralExpr)) {
            String type = call.getScope().get().toString();
            String simple = type.substring(type.lastIndexOf('.') + 1);
            return BOXES.contains(simple) && LibrarySymbols.qualified(call, "java.lang." + simple);
        }
        return initial.isLiteralExpr() || initial.isClassExpr() || initial.isObjectCreationExpr()
                || ConstantValues.evaluate(initial).isPresent()
                || LocalTypes.findDeclaration(value).filter(Parameter.class::isInstance)
                .filter(parameter -> !ConstantValues.isReassigned(parameter)).isPresent();
    }

    private static Expression unwrap(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        while (value.isCastExpr()) {
            value = Nodes.unwrap(value.asCastExpr().getExpression());
        }
        return value;
    }

    public static boolean nullUnboxed(MethodCallExpr method, MethodDeclaration target) {
        int count = Math.min(method.getArguments().size(), target.getParameters().size());
        for (int i = 0; i < count; i++) {
            Parameter formal = target.getParameter(i);
            if (formal.getType().isPrimitiveType() && !formal.isVarArgs()
                    && unwrap(method.getArgument(i)) instanceof MethodCallExpr matcher
                    && NULL_MATCHERS.contains(matcher.getNameAsString()) && MockitoSymbols.matcher(matcher)
                    && !(matcher.getNameAsString().equals("any") && !matcher.getArguments().isEmpty())) {
                return true;
            }
        }
        return false;
    }
}

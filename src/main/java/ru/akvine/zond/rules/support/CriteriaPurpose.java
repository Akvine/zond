package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.IfStmt;

/** Один и тот же предикат может выполняться для выборки сущностей, подсчёта и проверки существования. */
public enum CriteriaPurpose {
    SELECT, COUNT, EXISTS;

    public ArgumentFacts facts(Node body, Parameter query, String entity, InvocationFrame frame) {
        ArgumentFacts facts = new ArgumentFacts();
        if (frame.target() != null && frame.parent() != null) {
            for (int i = 0; i < frame.target().getParameters().size() && i < frame.invocation().getArguments().size(); i++) {
                Parameter parameter = frame.target().getParameter(i);
                if (InvocationNumbers.scalar(parameter.getType()) && !parameter.isVarArgs()) {
                    Object value = frame.parent().numbers().value(frame.invocation().getArgument(i));
                    if (value instanceof Boolean flag) {
                        facts.bind(parameter, flag);
                    }
                }
            }
        }
        for (BinaryExpr test : body.findAll(BinaryExpr.class)) {
            if (test.getOperator() != BinaryExpr.Operator.EQUALS && test.getOperator() != BinaryExpr.Operator.NOT_EQUALS) {
                continue;
            }
            Boolean match = compare(test.getLeft(), test.getRight(), query, entity, false);
            if (match != null) {
                facts.assume(test, match == (test.getOperator() == BinaryExpr.Operator.EQUALS));
            }
        }
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            Boolean match = null;
            if (call.getArguments().size() == 1 && call.getScope().isPresent()
                    && Evidence.named(call, "equals", "isAssignableFrom")) {
                match = compare(call.getScope().get(), call.getArgument(0), query, entity,
                        call.getNameAsString().equals("isAssignableFrom"));
            } else if (call.getNameAsString().equals("equals") && call.getArguments().size() == 2
                    && LibrarySymbols.on(call, "java.util.Objects")) {
                match = compare(call.getArgument(0), call.getArgument(1), query, entity, false);
            } else if (call.getNameAsString().equals("isPrimitive") && call.getArguments().isEmpty()
                    && call.getScope().isPresent() && resultType(call.getScope().get(), query)) {
                match = false;
            }
            if (match != null) {
                facts.assume(call, match);
            }
        }
        return facts;
    }

    public Boolean compare(Expression left, Expression right, Parameter query, String entity, boolean assignable) {
        Expression literal;
        boolean reversed = resultType(left, query);
        if (reversed) {
            literal = LocalTypes.initialExpression(right);
        } else if (resultType(right, query)) {
            literal = LocalTypes.initialExpression(left);
        } else {
            return null;
        }
        if (literal instanceof FieldAccessExpr field && field.getNameAsString().equals("TYPE")
                && (LibrarySymbols.constantOwner(field, "java.lang.Long") || LibrarySymbols.constantOwner(field, "java.lang.Integer"))) {
            return false;
        }
        if (!(literal instanceof ClassExpr type)) {
            return null;
        }
        String name = LocalTypes.typeName(type.getType());
        if (type.getType().isPrimitiveType()) {
            return false;
        }
        if (!LibraryTypes.compatible(type.getType(), "java.lang." + name)) {
            return !entity.isEmpty() && entity.equals(name) ? Boolean.valueOf(this == SELECT) : null;
        }
        return switch (name) {
            case "Long" -> this == COUNT;
            case "Integer" -> this == EXISTS;
            case "Number" -> assignable && !reversed && this != SELECT;
            case "Object" -> assignable && !reversed;
            case "String", "Void", "Boolean", "Float", "Double", "Short", "Byte", "Character" -> false;
            default -> !entity.isEmpty() && entity.equals(name) ? Boolean.valueOf(this == SELECT) : null;
        };
    }

    public static boolean resultType(Expression input, Parameter query) {
        return LocalTypes.initialExpression(input) instanceof MethodCallExpr call
                && call.getNameAsString().equals("getResultType") && call.getArguments().isEmpty()
                && onQuery(call, query);
    }

    public static boolean onQuery(MethodCallExpr call, Parameter query) {
        return query != null && call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == query;
    }

    public static boolean conditional(Node call, Node boundary, ArgumentFacts facts) {
        for (Node node = call; node != null && node != boundary; node = node.getParentNode().orElse(null)) {
            if (node instanceof IfStmt branch && facts.condition(branch.getCondition()).isEmpty()
                    || node instanceof ConditionalExpr || Nodes.isLoop(node)) {
                return true;
            }
        }
        return false;
    }
}

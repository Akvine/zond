package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;

import java.util.Set;

/** Точный индекс int после последовательности присваиваний и инкрементов без слияния путей. */
public final class LocalIndex {
    private static final int MAX_UPDATES = 12;

    private LocalIndex() {
    }

    public static Integer exact(Expression input, ArgumentFacts facts) {
        Expression value = Nodes.unwrap(input);
        UnaryExpr operation = value instanceof UnaryExpr update && ReachingDefinitions.isUpdate(update) ? update : null;
        Expression read = operation == null ? value : Nodes.unwrap(operation.getExpression());
        if (!(read instanceof NameExpr name)
                || !(LocalTypes.findDeclaration(name).orElse(null) instanceof VariableDeclarator variable)
                || !variable.getType().isPrimitiveType() || !variable.getTypeAsString().equals("int")
                || !ConstantValues.isReassigned(variable)) {
            return null;
        }
        LocalDefinitions definitions = new LocalDefinitions(name, facts);
        Integer current = previous(name, variable, definitions, facts, 0);
        if (current == null || operation == null || operation.getOperator() == UnaryExpr.Operator.POSTFIX_INCREMENT
                || operation.getOperator() == UnaryExpr.Operator.POSTFIX_DECREMENT) {
            return current;
        }
        return changed(current, operation);
    }

    public static Integer previous(NameExpr read, VariableDeclarator variable, LocalDefinitions definitions,
                                   ArgumentFacts facts, int depth) {
        if (depth >= MAX_UPDATES) {
            return null;
        }
        Set<Node> writes = definitions.reaching(read);
        if (writes.size() != 1) {
            return null;
        }
        Node write = writes.iterator().next();
        if (!Evidence.before(write, read)) {
            return null;
        }
        if (write instanceof UnaryExpr update && Nodes.unwrap(update.getExpression()) instanceof NameExpr target
                && LocalTypes.findDeclaration(target).orElse(null) == variable) {
            Integer before = previous(target, variable, definitions, facts, depth + 1);
            return before == null ? null : changed(before, update);
        }
        if (write != variable && !LocalDefinitions.sameTarget(write, variable)) {
            return null;
        }
        Expression source = LocalDefinitions.writtenValue(write);
        Object result = source == null ? null : facts.constant(source).orElse(null);
        return result instanceof Long number && number >= Integer.MIN_VALUE && number <= Integer.MAX_VALUE
                ? number.intValue() : null;
    }

    public static Integer changed(int previous, UnaryExpr update) {
        return switch (update.getOperator()) {
            case PREFIX_INCREMENT, POSTFIX_INCREMENT -> previous + 1;
            case PREFIX_DECREMENT, POSTFIX_DECREMENT -> previous - 1;
            default -> null;
        };
    }
}

package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** Обе альтернативы filter(A || B) присваивают ненулевое значение одной локальной переменной. */
public final class FilteredAlternatives {
    private FilteredAlternatives() {
    }

    public static void refine(IfStmt first, FlowState joined) {
        if (!(first.getElseStmt().orElse(null) instanceof IfStmt second) || second.getElseStmt().isPresent()
                || !(first.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return;
        }
        NameExpr target = assigned(first.getThenStmt());
        NameExpr other = assigned(second.getThenStmt());
        if (target == null || other == null || !target.getNameAsString().equals(other.getNameAsString())
                || !joined.get(target.getNameAsString()).isNullish()
                || !(LocalTypes.findDeclaration(target).orElse(null) instanceof VariableDeclarator variable)
                || LocalTypes.findDeclaration(other).orElse(null) != variable) {
            return;
        }
        VariableDeclarator element = declaration(block.getStatement(0));
        if (element == null) {
            return;
        }
        FilteredElements selection = FilteredElements.before(first, element).orElse(null);
        if (selection == null || !(selection.predicate() instanceof BinaryExpr alternatives)
                || alternatives.getOperator() != BinaryExpr.Operator.OR
                || !sameTest(alternatives.getLeft(), first.getCondition(), selection, 0)
                || !sameTest(alternatives.getRight(), second.getCondition(), selection, 0)) {
            return;
        }
        ElementProperties properties = new ElementProperties(selection);
        if (properties.stable() && intact(block, first, variable, properties)) {
            joined.refine(target.getNameAsString(), FlowValue.notNull("обе ветви фильтра присваивают объект", first));
        }
    }

    private static NameExpr assigned(Statement statement) {
        if (statement instanceof BlockStmt block && block.getStatements().size() == 1) {
            statement = block.getStatement(0);
        }
        if (statement.isExpressionStmt() && statement.asExpressionStmt().getExpression() instanceof AssignExpr assignment
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN && assignment.getValue().isObjectCreationExpr()
                && assignment.getTarget() instanceof NameExpr name) {
            return name;
        }
        return null;
    }

    private static boolean intact(BlockStmt block, IfStmt choice, VariableDeclarator assigned, ElementProperties properties) {
        boolean declared = false;
        for (int i = 1; i < block.getStatements().size(); i++) {
            Statement statement = block.getStatement(i);
            if (statement == choice) {
                return declared;
            }
            if (declaration(statement) == assigned && assigned.getInitializer().filter(Expression::isNullLiteralExpr).isPresent()) {
                declared = true;
            } else if (!statement.isExpressionStmt()
                    || !(statement.asExpressionStmt().getExpression() instanceof MethodCallExpr call)
                    || !properties.independentWrite(call)) {
                return false;
            }
        }
        return false;
    }

    private static VariableDeclarator declaration(Statement statement) {
        if (statement.isExpressionStmt() && statement.asExpressionStmt().getExpression() instanceof VariableDeclarationExpr decl
                && decl.getVariables().size() == 1) {
            return decl.getVariable(0);
        }
        return null;
    }

    private static boolean sameTest(Expression filter, Expression tested, FilteredElements selection, int depth) {
        if (depth > 20) {
            return false;
        }
        Expression expected = Nodes.unwrap(filter);
        Expression actual = Nodes.unwrap(tested);
        if (expected instanceof BinaryExpr a && actual instanceof BinaryExpr b) {
            return a.getOperator() == b.getOperator()
                    && sameTest(a.getLeft(), b.getLeft(), selection, depth + 1)
                    && sameTest(a.getRight(), b.getRight(), selection, depth + 1);
        }
        if (expected instanceof MethodCallExpr a && actual instanceof MethodCallExpr b) {
            return a.getNameAsString().equals(b.getNameAsString()) && a.getArguments().isEmpty()
                    && b.getArguments().isEmpty() && a.getScope().isPresent() && b.getScope().isPresent()
                    && sameTest(a.getScope().get(), b.getScope().get(), selection, depth + 1);
        }
        if (expected instanceof NameExpr a && actual instanceof NameExpr b) {
            Node arg = LocalTypes.findDeclaration(a).orElse(null);
            Node read = LocalTypes.findDeclaration(b).orElse(null);
            if (arg == selection.filter().getParameter(0)) {
                return read == selection.element();
            }
            return arg == read && (arg instanceof Parameter || arg instanceof VariableDeclarator variable
                    && variable.getParentNode().filter(VariableDeclarationExpr.class::isInstance).isPresent())
                    && !ConstantValues.isReassigned(arg);
        }
        return expected.isLiteralExpr() && expected.equals(actual);
    }
}

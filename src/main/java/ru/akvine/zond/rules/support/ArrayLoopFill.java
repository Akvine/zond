package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

/** Эквивалент Arrays.fill для простого цикла с неизменяемым значением и шагом единица. */
public final class ArrayLoopFill {
    private ArrayLoopFill() {
    }

    public static boolean apply(ArrayAccessExpr access, AssignExpr write, BlockStmt block,
                                List<Expression> cells, Predicate<Expression> alias) {
        if (!(ValueOrigins.parent(write) instanceof ExpressionStmt assignment)) {
            return false;
        }
        Statement body = assignment;
        if (assignment.getParentNode().orElse(null) instanceof BlockStmt braces && braces.getStatements().size() == 1) {
            body = braces;
        }
        if (!(body.getParentNode().orElse(null) instanceof ForStmt loop) || loop.getBody() != body
                || loop.getParentNode().orElse(null) != block || loop.getInitialization().size() != 1
                || !(loop.getInitialization().get(0) instanceof VariableDeclarationExpr locals)
                || locals.getVariables().size() != 1 || loop.getUpdate().size() != 1
                || !(loop.getUpdate().get(0) instanceof UnaryExpr update)
                || !(loop.getCompare().map(Nodes::unwrap).orElse(null) instanceof BinaryExpr test)) {
            return false;
        }
        VariableDeclarator counter = locals.getVariable(0);
        if (!counter.getTypeAsString().equals("int") || !references(access.getIndex(), counter)
                || !references(update.getExpression(), counter) || !references(test.getLeft(), counter)
                || update.getOperator() != UnaryExpr.Operator.POSTFIX_INCREMENT
                && update.getOperator() != UnaryExpr.Operator.PREFIX_INCREMENT
                || test.getOperator() != BinaryExpr.Operator.LESS && test.getOperator() != BinaryExpr.Operator.LESS_EQUALS) {
            return false;
        }
        Expression value = Nodes.unwrap(write.getValue());
        if (!value.isLiteralExpr() && (!value.isNameExpr() || references(value, counter) || alias.test(value))) {
            return false;
        }
        int start = counter.getInitializer().map(v -> LocalArraySnapshot.index(v, cells.size(), alias)).orElse(-1);
        int end = LocalArraySnapshot.index(test.getRight(), cells.size(), alias);
        if (start < 0 || end < 0 || start > end) {
            return false;
        }
        if (test.getOperator() == BinaryExpr.Operator.LESS_EQUALS) {
            end++;
        }
        if (end > cells.size()) {
            return false;
        }
        Collections.fill(cells.subList(start, end), value);
        return true;
    }

    public static boolean references(Expression value, Node declaration) {
        Expression current = Nodes.unwrap(value);
        return current.isNameExpr() && LocalTypes.findDeclaration(current).orElse(null) == declaration;
    }
}

package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LiteralExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import ru.akvine.zond.rules.support.LocalTypes;

/**
 * Идём от проверяемой операции к началу метода. Отбрасываем только вычисления локальных
 * примитивов, которые не влияют на оставшиеся инструкции и не могут прервать путь.
 */
public final class ProbeSlice {
    private final Set<String> needed = new HashSet<>();

    public ProbeSlice(Expression goal) {
        include(goal);
    }

    public void include(Node source) {
        source.walk(NameExpr.class, name -> needed.add(name.getNameAsString()));
    }

    public boolean needs(String name) {
        return needed.contains(name);
    }

    public List<Statement> preceding(BlockStmt block, Node child) {
        int position = 0;
        while (position < block.getStatements().size() && block.getStatement(position) != child) {
            position++;
        }
        List<Statement> retained = new ArrayList<>();
        for (int i = position - 1; i >= 0; i--) {
            Statement statement = block.getStatement(i);
            if (!discardable(statement)) {
                retained.add(statement);
                include(statement);
            }
        }
        Collections.reverse(retained);
        return retained;
    }

    public boolean discardable(Statement statement) {
        if (!(statement instanceof ExpressionStmt line)) {
            return statement.isEmptyStmt();
        }
        Expression expression = line.getExpression();
        if (expression instanceof VariableDeclarationExpr declaration) {
            for (VariableDeclarator variable : declaration.getVariables()) {
                if (!variable.getType().isPrimitiveType() || needs(variable.getNameAsString())
                        || variable.getInitializer().filter(value -> !total(value)).isPresent()) {
                    return false;
                }
            }
            return true;
        }
        return expression instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && assignment.getTarget() instanceof NameExpr target && !needs(target.getNameAsString())
                && localPrimitive(target) && total(assignment.getValue());
    }

    public static boolean localPrimitive(NameExpr name) {
        Node declaration = LocalTypes.findDeclaration(name).orElse(null);
        return declaration instanceof Parameter parameter && !parameter.isVarArgs() && parameter.getType().isPrimitiveType()
                || declaration instanceof VariableDeclarator variable && variable.getType().isPrimitiveType()
                        && variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr;
    }

    public static boolean total(Expression raw) {
        Node.PreOrderIterator nodes = new Node.PreOrderIterator(raw);
        while (nodes.hasNext()) {
            if (!(nodes.next() instanceof Expression expression)) {
                continue;
            }
            boolean safe = switch (expression) {
                case LiteralExpr literal -> literal.isBooleanLiteralExpr() || literal.isCharLiteralExpr()
                        || literal.isDoubleLiteralExpr() || literal.isIntegerLiteralExpr() || literal.isLongLiteralExpr();
                case NameExpr name -> localPrimitive(name);
                case CastExpr cast -> cast.getType().isPrimitiveType();
                case UnaryExpr unary -> !FlowAccesses.isUpdate(unary);
                case BinaryExpr binary -> binary.getOperator() != BinaryExpr.Operator.DIVIDE
                        && binary.getOperator() != BinaryExpr.Operator.REMAINDER;
                default -> expression.isEnclosedExpr();
            };
            if (!safe) {
                return false;
            }
        }
        return true;
    }
}

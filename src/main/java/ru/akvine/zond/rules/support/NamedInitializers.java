package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;

import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class NamedInitializers {
    private final Map<BlockStmt, String> returnedObjects = new IdentityHashMap<>();

    // Полю можно дать начальное значение и вне объявления. Ветвления и изменения чужого объекта сюда не входят.
    public boolean initializesField(AssignExpr assignment) {
        if (assignment.getOperator() != AssignExpr.Operator.ASSIGN
                || !(assignment.getParentNode().orElse(null) instanceof ExpressionStmt statement)
                || !(statement.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        Expression target = assignment.getTarget();
        Node owner = block.getParentNode().orElse(null);
        if (owner instanceof ConstructorDeclaration) {
            return LocalTypes.findDeclaration(target)
                    .filter(VariableDeclarator.class::isInstance)
                    .flatMap(Node::getParentNode)
                    .filter(FieldDeclaration.class::isInstance)
                    .map(FieldDeclaration.class::cast)
                    .filter(field -> !field.isStatic())
                    .isPresent();
        }
        return owner instanceof MethodDeclaration && target instanceof FieldAccessExpr field
                && field.getScope().isNameExpr() && field.getScope().asNameExpr().getNameAsString()
                .equals(returnedObjects.computeIfAbsent(block, this::returnedObject));
    }

    // Короткая фабрика вида T result = new T(); result.limit = 10; return result;
    private String returnedObject(BlockStmt block) {
        int last = block.getStatements().size() - 1;
        if (last < 2 || !(block.getStatement(0) instanceof ExpressionStmt first)
                || !first.getExpression().isVariableDeclarationExpr()) {
            return "";
        }
        List<VariableDeclarator> variables = first.getExpression().asVariableDeclarationExpr().getVariables();
        if (variables.size() != 1
                || variables.getFirst().getInitializer().filter(Expression::isObjectCreationExpr).isEmpty()) {
            return "";
        }
        String name = variables.getFirst().getNameAsString();
        if (!(block.getStatement(last) instanceof ReturnStmt result)
                || result.getExpression().map(Nodes::unwrap).filter(Expression::isNameExpr)
                .filter(expression -> expression.asNameExpr().getNameAsString().equals(name)).isEmpty()) {
            return "";
        }
        Set<String> fields = new HashSet<>();
        for (int index = 1; index < last; index++) {
            Statement statement = block.getStatement(index);
            if (!(statement instanceof ExpressionStmt expression)
                    || !(expression.getExpression() instanceof AssignExpr assignment)
                    || assignment.getOperator() != AssignExpr.Operator.ASSIGN
                    || !(assignment.getTarget() instanceof FieldAccessExpr field)
                    || !field.getScope().isNameExpr()
                    || !field.getScope().asNameExpr().getNameAsString().equals(name)
                    || !fields.add(field.getNameAsString())) {
                return "";
            }
        }
        return name;
    }
}

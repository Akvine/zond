package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** Первый next() сразу после создания итератора из непустой неизменяемой копии. */
public final class SnapshotIterator {
    private SnapshotIterator() {
    }

    public static boolean firstRead(MethodCallExpr use) {
        if (use.getScope().isEmpty() || !(use.getParentNode().orElse(null) instanceof ReturnStmt result)
                || !(result.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        Expression scope = Nodes.unwrap(use.getScope().orElseThrow());
        if (scope instanceof MethodCallExpr factory) {
            return nonEmptySource(factory);
        }
        if (!(LocalTypes.findDeclaration(scope).orElse(null) instanceof VariableDeclarator iterator)) {
            return false;
        }
        int index = block.getStatements().indexOf(result);
        if (index < 1 || !block.getStatement(index - 1).isExpressionStmt()) {
            return false;
        }
        Expression previous = block.getStatement(index - 1).asExpressionStmt().getExpression();
        if (previous instanceof VariableDeclarationExpr locals && locals.getVariables().size() == 1
                && locals.getVariable(0) == iterator) {
            return iterator.getInitializer().filter(SnapshotIterator::nonEmptySource).isPresent();
        }
        return previous instanceof AssignExpr assignment && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == iterator
                && nonEmptySource(assignment.getValue()) && isolated(iterator);
    }

    public static boolean nonEmptySource(Expression source) {
        if (!(Nodes.unwrap(source) instanceof MethodCallExpr call) || !call.getNameAsString().equals("iterator")
                || !call.getArguments().isEmpty() || call.getScope().isEmpty()
                || !(LocalTypes.findDeclaration(call.getScope().get()).orElse(null) instanceof VariableDeclarator items)
                || !(items.getParentNode().orElse(null) instanceof FieldDeclaration field)
                || !field.isFinal() || field.isStatic() || items.getInitializer().isPresent()
                || !(field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || owner.getConstructors().isEmpty()) {
            return false;
        }
        return owner.getConstructors().stream().allMatch(constructor -> assigned(constructor, items));
    }

    public static boolean assigned(ConstructorDeclaration constructor, VariableDeclarator items) {
        for (Statement statement : constructor.getBody().getStatements()) {
            if (statement.isExpressionStmt() && statement.asExpressionStmt().getExpression() instanceof AssignExpr assignment
                    && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                    && LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == items
                    && Nodes.unwrap(assignment.getValue()) instanceof MethodCallExpr copy
                    && copy.getNameAsString().equals("copyOf") && LibrarySymbols.on(copy, "java.util.List")
                    && copy.getArguments().size() == 1) {
                Expression input = Nodes.unwrap(copy.getArgument(0));
                return LocalTypes.findDeclaration(input).orElse(null) instanceof Parameter parameter
                        && parameter.getParentNode().orElse(null) == constructor && !ConstantValues.isReassigned(parameter)
                        && FirstElementGuard.proven(input, copy, false);
            }
        }
        return false;
    }

    /** Для разделяемого итератора проверяем все обращения, включая передачу ссылки наружу. */
    public static boolean isolated(VariableDeclarator iterator) {
        if (!(iterator.getParentNode().orElse(null) instanceof FieldDeclaration field)) {
            return true;
        }
        if (!field.isPrivate() || field.isStatic()
                || !(field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)) {
            return false;
        }
        for (Expression reference : owner.findAll(Expression.class, value ->
                (value.isNameExpr() && value.asNameExpr().getNameAsString().equals(iterator.getNameAsString())
                        || value.isFieldAccessExpr()
                        && value.asFieldAccessExpr().getNameAsString().equals(iterator.getNameAsString()))
                        && LocalTypes.findDeclaration(value).orElse(null) == iterator)) {
            Node parent = reference.getParentNode().orElse(null);
            boolean assigned = parent instanceof AssignExpr assignment && assignment.getTarget() == reference
                    && assignment.getParentNode().filter(ExpressionStmt.class::isInstance).isPresent();
            if (assigned && reference.findAncestor(ConstructorDeclaration.class)
                    .filter(constructor -> constructor.getParentNode().orElse(null) == owner).isPresent()) {
                continue;
            }
            MethodDeclaration method = reference.findAncestor(MethodDeclaration.class).orElse(null);
            if (method == null || !method.isSynchronized() || method.isStatic()
                    || method.getParentNode().orElse(null) != owner || Nodes.isInNestedScope(reference, method)
                    || !assigned && (!(parent instanceof MethodCallExpr call) || call.getScope().orElse(null) != reference)) {
                return false;
            }
        }
        return true;
    }
}

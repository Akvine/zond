package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.Statement;

import java.util.List;

/** Узкий случай создания объекта, который пуст или лишь копирует аргументы в собственные поля. */
public final class LocalConstruction {
    private LocalConstruction() {
    }

    public static boolean onlyInitializes(ObjectCreationExpr creation, TypeDeclaration<?> type) {
        if (!(type instanceof ClassOrInterfaceDeclaration owner) || owner.isInterface()
                || !owner.getExtendedTypes().isEmpty() || !owner.getImplementedTypes().isEmpty()
                || creation.getAnonymousClassBody().isPresent() || !owner.getAnnotations().isEmpty()
                || owner.getMembers().stream().anyMatch(InitializerDeclaration.class::isInstance)
                || owner.getFields().stream().flatMap(field -> field.getVariables().stream())
                        .anyMatch(variable -> variable.getInitializer().isPresent())) {
            return false;
        }
        List<ConstructorDeclaration> targets = owner.getConstructors().stream()
                .filter(constructor -> ReturnContracts.accepts(constructor, creation.getArguments().size())).toList();
        if (targets.size() != 1 || !targets.getFirst().getAnnotations().isEmpty()
                || !targets.getFirst().getThrownExceptions().isEmpty()) {
            return false;
        }
        for (Statement statement : targets.getFirst().getBody().getStatements()) {
            if (!statement.isExpressionStmt()) {
                return false;
            }
            Expression value = statement.asExpressionStmt().getExpression();
            if (value instanceof MethodCallExpr call) {
                if (!setter(call, owner)) {
                    return false;
                }
            } else if (!initialization(value, owner)) {
                return false;
            }
        }
        return true;
    }

    public static boolean setter(MethodCallExpr call, TypeDeclaration<?> owner) {
        if (call.getArguments().size() != 1 || !simpleValue(call.getArgument(0))
                || !call.getNameAsString().startsWith("set")) {
            return false;
        }
        if (call.getScope().isEmpty() || call.getScope().get().isThisExpr()) {
            if (call.findAncestor(ConstructorDeclaration.class)
                    .filter(constructor -> constructor.getParentNode().orElse(null) == owner).isEmpty()) {
                return false;
            }
        } else {
            Expression receiver = call.getScope().get();
            if (LocalTypes.stableLocal(receiver).flatMap(VariableDeclarator::getInitializer)
                    .filter(Expression::isObjectCreationExpr).map(Expression::asObjectCreationExpr)
                    .filter(value -> value.getAnonymousClassBody().isEmpty()
                            && value.getType().getNameAsString().equals(owner.getNameAsString())).isEmpty()) {
                return false;
            }
        }
        List<MethodDeclaration> overloads = owner.getMethodsByName(call.getNameAsString());
        if (overloads.size() != 1) {
            return false;
        }
        MethodDeclaration method = overloads.getFirst();
        return !method.isStatic() && !method.isSynchronized() && method.getAnnotations().isEmpty()
                && method.getParameters().size() == 1 && method.getType().isVoidType()
                && method.getBody().filter(body -> body.getStatements().size() == 1)
                        .map(body -> body.getStatement(0)).filter(Statement::isExpressionStmt)
                        .filter(stmt -> initialization(stmt.asExpressionStmt().getExpression(), owner)).isPresent();
    }

    public static boolean initialization(Expression value, TypeDeclaration<?> owner) {
        if (!(value instanceof AssignExpr assignment) || assignment.getOperator() != AssignExpr.Operator.ASSIGN
                || !simpleValue(assignment.getValue())) {
            return false;
        }
        Expression target = assignment.getTarget();
        return LocalTypes.findDeclaration(target).filter(VariableDeclarator.class::isInstance)
                .flatMap(node -> node.getParentNode()).filter(FieldDeclaration.class::isInstance)
                .map(FieldDeclaration.class::cast).filter(field -> !field.isStatic() && !field.isVolatile()
                        && field.getParentNode().orElse(null) == owner).isPresent();
    }

    public static boolean simpleValue(Expression value) {
        return value.isLiteralExpr() || value.isNameExpr() && LocalTypes.findDeclaration(value)
                .filter(Parameter.class::isInstance).isPresent();
    }
}

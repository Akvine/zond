package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.List;

/** Свойство возвращает значение поля без преобразования, в том числе через сгенерированный геттер. */
public final class DirectProperties {
    private DirectProperties() {
    }

    public static boolean directGetter(ClassOrInterfaceDeclaration entity, String property, String getter) {
        for (ClassOrInterfaceDeclaration type : hierarchy(entity)) {
            for (MethodDeclaration method : type.getMethodsByName(getter)) {
                if (method.getParameters().isEmpty()) {
                    return !method.isStatic() && method.getBody().filter(body -> body.getStatements().size() == 1)
                            .map(body -> body.getStatement(0)).filter(ReturnStmt.class::isInstance)
                            .map(ReturnStmt.class::cast).flatMap(ReturnStmt::getExpression)
                            .map(Nodes::unwrap).filter(expression -> isField(expression, property)).isPresent();
                }
            }
            FieldDeclaration field = type.getFieldByName(property).orElse(null);
            if (field != null) {
                return LombokAccessors.of(type).getter(getter)
                        .filter(result -> field.getVariables().stream().anyMatch(variable ->
                                variable.getNameAsString().equals(property) && variable.getType() == result))
                        .isPresent();
            }
        }
        return false;
    }

    public static boolean trivialAccessor(MethodDeclaration method) {
        if (method.isStatic() || method.getBody().isEmpty()) {
            return false;
        }
        List<Statement> statements = method.getBody().get().getStatements();
        String name = method.getNameAsString();
        if (method.getParameters().isEmpty() && (name.startsWith("get") || name.startsWith("is"))
                && statements.size() == 1 && statements.getFirst() instanceof ReturnStmt result) {
            return result.getExpression().filter(DirectProperties::instanceField).isPresent();
        }
        if (!name.startsWith("set") || method.getParameters().size() != 1
                || statements.isEmpty() || statements.size() > 2 || !statements.getFirst().isExpressionStmt()) {
            return false;
        }
        if (statements.size() == 2 && (!(statements.getLast() instanceof ReturnStmt result)
                || result.getExpression().filter(Expression::isThisExpr).isEmpty())) {
            return false;
        }
        return statements.getFirst().asExpressionStmt().getExpression() instanceof AssignExpr assignment
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && instanceField(assignment.getTarget())
                && LocalTypes.findDeclaration(assignment.getValue()).orElse(null) == method.getParameter(0);
    }

    private static boolean instanceField(Expression expression) {
        return LocalTypes.findDeclaration(expression).filter(VariableDeclarator.class::isInstance)
                .flatMap(variable -> variable.getParentNode().filter(FieldDeclaration.class::isInstance))
                .map(FieldDeclaration.class::cast).filter(field -> !field.isStatic()).isPresent();
    }

    public static boolean simpleAccessors(ClassOrInterfaceDeclaration type, String property) {
        String suffix = Character.toUpperCase(property.charAt(0)) + property.substring(1);
        if (!directGetter(type, property, "get" + suffix)) {
            return false;
        }
        List<MethodDeclaration> setters = type.getMethodsByName("set" + suffix);
        if (setters.isEmpty()) {
            return type.getFieldByName(property).filter(field -> Lombok.hasSetter(type, field)).isPresent();
        }
        if (setters.size() != 1 || setters.getFirst().getParameters().size() != 1 || setters.getFirst().getBody().isEmpty()) {
            return false;
        }
        MethodDeclaration setter = setters.getFirst();
        List<Statement> statements = setter.getBody().get().getStatements();
        String parameter = setter.getParameter(0).getNameAsString();
        return statements.size() == 1 && statements.getFirst().isExpressionStmt()
                && statements.getFirst().asExpressionStmt().getExpression() instanceof AssignExpr assignment
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && isField(assignment.getTarget(), property)
                && (!parameter.equals(property) || assignment.getTarget().isFieldAccessExpr())
                && assignment.getValue().isNameExpr() && assignment.getValue().asNameExpr().getNameAsString().equals(parameter);
    }

    private static boolean isField(Expression expression, String property) {
        return expression.isNameExpr() && expression.asNameExpr().getNameAsString().equals(property)
                || expression.isFieldAccessExpr() && expression.asFieldAccessExpr().getScope().isThisExpr()
                && expression.asFieldAccessExpr().getNameAsString().equals(property);
    }

    public static List<ClassOrInterfaceDeclaration> hierarchy(ClassOrInterfaceDeclaration type) {
        List<ClassOrInterfaceDeclaration> hierarchy = new ArrayList<>();
        hierarchy.add(type);
        ProjectDeclarations.of(type).ancestors(type).stream().filter(ClassOrInterfaceDeclaration.class::isInstance)
                .map(ClassOrInterfaceDeclaration.class::cast).forEach(hierarchy::add);
        return hierarchy;
    }
}

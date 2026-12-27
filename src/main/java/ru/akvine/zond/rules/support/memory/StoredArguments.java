package ru.akvine.zond.rules.support.memory;

import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.List;

/** Аргумент попадает в поле. Передача в произвольный конструктор сама по себе этого не гарантирует. */
public final class StoredArguments {
    private StoredArguments() {
    }

    public static boolean stores(ProjectClasses classes, ObjectCreationExpr creation, int index) {
        if (LibraryTypes.isType(creation.getType(), "java.util.concurrent.atomic.AtomicReference")
                || LibraryTypes.isType(creation.getType(), "java.util.AbstractMap.SimpleEntry")
                || LibraryTypes.isType(creation.getType(), "java.util.AbstractMap.SimpleImmutableEntry")) {
            return true;
        }
        TypeDeclaration<?> target = classes.resolveType(creation.getType()).orElse(null);
        if (target == null) {
            return false;
        }
        int count = creation.getArguments().size();
        List<ConstructorDeclaration> options = target.getConstructors().stream()
                .filter(constructor -> constructor.getParameters().size() == count).toList();
        if (options.isEmpty() && target instanceof RecordDeclaration record && record.getParameters().size() == count
                && record.getMembers().stream().noneMatch(member -> member.isCompactConstructorDeclaration())) {
            return !record.getParameter(index).getType().isPrimitiveType();
        }
        if (options.size() != 1) {
            return false;
        }
        ConstructorDeclaration constructor = options.get(0);
        Parameter parameter = constructor.getParameter(index);
        if (parameter.getType().isPrimitiveType() || ConstantValues.isReassigned(parameter)) {
            return false;
        }
        for (Statement statement : constructor.getBody().getStatements()) {
            if (statement.isExpressionStmt() && statement.asExpressionStmt().getExpression() instanceof AssignExpr set
                    && set.getOperator() == AssignExpr.Operator.ASSIGN
                    && ReferenceOrigins.declaration(set.getValue()) == parameter
                    && ReferenceOrigins.declaration(set.getTarget()) instanceof VariableDeclarator variable
                    && !variable.getType().isPrimitiveType()
                    && variable.getParentNode().orElse(null) instanceof FieldDeclaration field && !field.isStatic()
                    && field.getParentNode().orElse(null) == target
                    && (field.isFinal() || field.isPrivate() && assignedOnlyOnce(target, variable, set))) {
                return true;
            }
        }
        return false;
    }

    private static boolean assignedOnlyOnce(TypeDeclaration<?> owner, VariableDeclarator variable, AssignExpr initial) {
        return owner.findFirst(AssignExpr.class, other -> other != initial
                && ReferenceOrigins.declaration(other.getTarget()) == variable).isEmpty();
    }
}

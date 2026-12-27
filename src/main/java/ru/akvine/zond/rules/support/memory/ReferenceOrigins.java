package ru.akvine.zond.rules.support.memory;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.TypeExpr;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;

/** Разделяет тождество объекта и значение выражения, которым объект был создан. */
public final class ReferenceOrigins {
    private static final int MAX_ALIASES = 8;

    private ReferenceOrigins() {
    }

    public static Expression unwrap(Expression expression) {
        Expression current = Nodes.unwrap(expression);
        while (current.isCastExpr()) {
            current = Nodes.unwrap(current.asCastExpr().getExpression());
        }
        return current;
    }

    public static Node declaration(Expression expression) {
        Expression value = unwrap(expression);
        if (value.isThisExpr()) {
            String name = value.asThisExpr().getTypeName().map(type -> type.getIdentifier()).orElse("");
            for (Node scope = value; scope != null; scope = scope.getParentNode().orElse(null)) {
                if (scope instanceof TypeDeclaration<?> owner && (name.isEmpty() || owner.getNameAsString().equals(name))) {
                    return owner;
                }
            }
            return null;
        }
        // JavaParser может разобрать receiver::close как ссылку с типом слева.
        if (value instanceof TypeExpr type && type.getParentNode().orElse(null) instanceof MethodReferenceExpr) {
            return LocalTypes.findDeclaration(type, type.getType().asString()).orElse(null);
        }
        return LocalTypes.findDeclaration(value).orElse(null);
    }

    public static Node identity(Expression expression) {
        Node root = declaration(expression);
        for (int step = 0; step < MAX_ALIASES && root instanceof VariableDeclarator variable; step++) {
            Expression value = initializer(variable);
            Node next = value == null ? null : declaration(value);
            if (next == null || next == root || next instanceof VariableDeclarator alias && !stable(alias)) {
                break;
            }
            root = next;
        }
        return root;
    }

    public static Expression source(Expression expression) {
        Expression value = unwrap(expression);
        for (int step = 0; step < MAX_ALIASES; step++) {
            if (!(declaration(value) instanceof VariableDeclarator variable)) {
                break;
            }
            Expression next = initializer(variable);
            if (next == null || next == value) {
                break;
            }
            value = unwrap(next);
        }
        return value;
    }

    public static boolean stable(VariableDeclarator variable) {
        if (variable.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            return field.isFinal();
        }
        return !ConstantValues.isReassigned(variable);
    }

    public static Expression initializer(VariableDeclarator variable) {
        if (!stable(variable)) {
            return null;
        }
        if (variable.getInitializer().isPresent()) {
            return variable.getInitializer().get();
        }
        if (!(variable.getParentNode().orElse(null) instanceof FieldDeclaration field) || field.isStatic()
                || !(field.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
            return null;
        }
        List<ConstructorDeclaration> constructors = owner.getConstructors();
        if (constructors.size() == 1) {
            for (Statement statement : constructors.get(0).getBody().getStatements()) {
                if (statement.isExpressionStmt() && statement.asExpressionStmt().getExpression() instanceof AssignExpr set
                        && set.getOperator() == AssignExpr.Operator.ASSIGN && declaration(set.getTarget()) == variable) {
                    return set.getValue();
                }
            }
        }
        return null;
    }

    public static boolean sameReceiver(MethodCallExpr left, MethodCallExpr right) {
        Node first = left.getScope().map(ReferenceOrigins::identity).orElse(null);
        return first != null && right.getScope().map(ReferenceOrigins::identity).orElse(null) == first;
    }
}

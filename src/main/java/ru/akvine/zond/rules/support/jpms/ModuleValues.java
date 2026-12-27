package ru.akvine.zond.rules.support.jpms;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.List;
import java.util.Optional;

/** Вычисляет только явно заданные константы и простые локальные фабрики без виртуальной диспетчеризации. */
public final class ModuleValues {
    private static final int MAX_LINKS = 12;

    private ModuleValues() {
    }

    public static Expression resolve(Expression expression) {
        Expression current = expression;
        for (int step = 0; step < MAX_LINKS; step++) {
            current = LocalTypes.initialExpression(current);
            if (current instanceof CastExpr cast) {
                current = cast.getExpression();
            } else if (current instanceof MethodCallExpr call) {
                Expression value = helper(call).flatMap(ModuleValues::singleReturn).orElse(null);
                if (value == null) {
                    break;
                }
                current = value;
            } else {
                VariableDeclarator constant = constant(current);
                if (constant == null || constant.getInitializer().isEmpty()) {
                    break;
                }
                current = constant.getInitializer().get();
            }
        }
        return current;
    }

    public static Optional<Expression> singleReturn(MethodDeclaration method) {
        BlockStmt body = method.getBody().orElse(null);
        if (body == null || body.getStatements().isEmpty()) {
            return Optional.empty();
        }
        for (int i = 0; i + 1 < body.getStatements().size(); i++) {
            if (!(body.getStatement(i) instanceof ExpressionStmt statement)
                    || !statement.getExpression().isVariableDeclarationExpr()) {
                return Optional.empty();
            }
        }
        return body.getStatements().getLast().orElse(null) instanceof ReturnStmt result
                ? result.getExpression() : Optional.empty();
    }

    public static Optional<MethodDeclaration> helper(MethodCallExpr call) {
        if (!call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        TypeDeclaration<?> owner = enclosing(call);
        if (owner == null || call.getScope().isPresent() && !sameOwner(call.getScope().get(), owner)) {
            return Optional.empty();
        }
        List<MethodDeclaration> methods = owner.getMethodsByName(call.getNameAsString()).stream()
                .filter(method -> method.getParameters().isEmpty())
                .filter(method -> method.isStatic() || method.isPrivate() || method.isFinal())
                .toList();
        return methods.size() == 1 ? Optional.of(methods.getFirst()) : Optional.empty();
    }

    private static VariableDeclarator constant(Expression expression) {
        VariableDeclarator variable;
        if (expression instanceof FieldAccessExpr access) {
            TypeDeclaration<?> owner = enclosing(access);
            if (owner == null || !sameOwner(access.getScope(), owner)) {
                return null;
            }
            variable = LocalTypes.findField(access, access.getNameAsString()).orElse(null);
        } else if (expression.isNameExpr()) {
            variable = LocalTypes.findDeclaration(expression).filter(VariableDeclarator.class::isInstance)
                    .map(VariableDeclarator.class::cast).orElse(null);
        } else {
            return null;
        }
        if (variable != null && variable.getParentNode().orElse(null) instanceof FieldDeclaration field
                && field.isStatic() && field.isFinal()) {
            return variable;
        }
        return null;
    }

    private static boolean sameOwner(Expression scope, TypeDeclaration<?> owner) {
        return scope.isThisExpr() || scope.isNameExpr() && scope.asNameExpr().getNameAsString()
                .equals(owner.getNameAsString()) && LocalTypes.findDeclaration(scope).isEmpty();
    }

    private static TypeDeclaration<?> enclosing(Node site) {
        for (Node node = site; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof TypeDeclaration<?> type) {
                return type;
            }
        }
        return null;
    }
}

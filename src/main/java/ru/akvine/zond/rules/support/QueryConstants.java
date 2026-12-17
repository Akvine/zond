package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Optional;

/** Вычисляет только неизменяемые фрагменты запроса. Код анализируемого приложения не вызывается. */
public final class QueryConstants {
    private static final int MAX_NODES = 256;
    private static final int MAX_LENGTH = 131_072;
    private static final int MAX_DEPTH = 64;
    private int remaining = MAX_NODES;

    public Optional<String> resolve(Expression expression) {
        StringBuilder text = new StringBuilder();
        return append(expression, text, 0) ? Optional.of(text.toString()) : Optional.empty();
    }

    public boolean append(Expression expression, StringBuilder text, int depth) {
        // Ограничиваем и циклы ссылок, и экспоненциальное раскрытие повторяющихся фрагментов.
        if (depth > MAX_DEPTH || --remaining < 0) {
            return false;
        }
        Expression value = Nodes.unwrap(expression);
        if (value instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS) {
            return append(binary.getLeft(), text, depth + 1) && append(binary.getRight(), text, depth + 1);
        }
        if (value instanceof NameExpr || value instanceof FieldAccessExpr) {
            Optional<VariableDeclarator> variable = variable(value);
            if (variable.isEmpty() || !stable(variable.get())) {
                return false;
            }
            return variable.get().getInitializer().filter(init -> append(init, text, depth + 1)).isPresent();
        }
        Optional<String> literal = StringLiterals.textOf(value);
        if (literal.isEmpty() || literal.get().length() > MAX_LENGTH - text.length()) {
            return false;
        }
        text.append(literal.get());
        return true;
    }

    public static boolean stable(VariableDeclarator variable) {
        Node parent = variable.getParentNode().orElse(null);
        if (parent instanceof FieldDeclaration field) {
            return field.isFinal() || field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner
                    && owner.isInterface();
        }
        return !ConstantValues.isReassigned(variable);
    }

    public static Optional<VariableDeclarator> variable(Expression value) {
        Optional<Node> local = LocalTypes.findDeclaration(value);
        if (local.isPresent()) {
            return local.filter(VariableDeclarator.class::isInstance).map(VariableDeclarator.class::cast);
        }
        if (value instanceof FieldAccessExpr field && field.getScope() instanceof NameExpr type
                && LocalTypes.findDeclaration(type).isEmpty()) {
            return constantField(value, type.getNameAsString(), field.getNameAsString());
        }
        if (value instanceof NameExpr name && value.findCompilationUnit().isPresent()) {
            String suffix = "." + name.getNameAsString();
            for (ImportDeclaration item : value.findCompilationUnit().get().getImports()) {
                String imported = item.getNameAsString();
                if (item.isStatic() && !item.isAsterisk() && imported.endsWith(suffix)) {
                    String owner = imported.substring(0, imported.length() - suffix.length());
                    return constantField(value, owner, name.getNameAsString());
                }
            }
        }
        return Optional.empty();
    }

    public static Optional<VariableDeclarator> constantField(Expression use, String owner, String name) {
        Optional<TypeDeclaration<?>> type = ProjectDeclarations.of(use).find(owner, use);
        return type.flatMap(declaration -> LocalTypes.memberField(declaration.getMembers(), name));
    }
}

package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Optional;

/** Общие для вычисления выражений и SQL правила поиска локальных и импортированных констант. */
public final class ConstantDeclarations {
    private ConstantDeclarations() {
    }

    public static boolean stable(VariableDeclarator variable) {
        Node parent = variable.getParentNode().orElse(null);
        if (parent instanceof FieldDeclaration field) {
            return field.isFinal() || field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner
                    && owner.isInterface();
        }
        return Nodes.enclosingCallable(variable).isPresent() && !ConstantValues.isReassigned(variable);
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
        return type.flatMap(declaration -> DeclaredMembers.of(declaration).field(name))
                .filter(variable -> variable.getParentNode().orElse(null) instanceof FieldDeclaration field
                        && (field.isStatic() || field.getParentNode().orElse(null)
                        instanceof ClassOrInterfaceDeclaration ownerType && ownerType.isInterface()));
    }
}

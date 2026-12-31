package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.loaders.StaticMemberImports;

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
        return externalField(value);
    }

    /** Вызывается после поиска в лексической области, включая локальные имена, затеняющие импорт. */
    public static Optional<VariableDeclarator> externalField(Expression value) {
        if (value instanceof FieldAccessExpr field) {
            String owner = qualifier(field.getScope());
            if (!owner.isEmpty()) {
                return constantField(value, owner, field.getNameAsString());
            }
        } else if (value instanceof NameExpr name) {
            CompilationUnit unit = value.findCompilationUnit().orElse(null);
            if (unit == null) {
                return Optional.empty();
            }
            String member = name.getNameAsString();
            VariableDeclarator selected = null;
            for (String owner : StaticMemberImports.of(unit).owners(member)) {
                VariableDeclarator candidate = constantField(value, owner, member).orElse(null);
                if (candidate != null) {
                    if (selected != null && selected != candidate) {
                        return Optional.empty();
                    }
                    selected = candidate;
                }
            }
            return Optional.ofNullable(selected);
        }
        return Optional.empty();
    }

    public static String qualifier(Expression scope) {
        Expression root = scope;
        int depth = 0;
        while (root instanceof FieldAccessExpr field && depth++ < 32) {
            root = field.getScope();
        }
        if (!(root instanceof NameExpr name) || LocalTypes.findDeclaration(name).isPresent()) {
            return "";
        }
        if (root == scope) {
            return name.getNameAsString();
        }
        String[] parts = new String[depth + 1];
        parts[0] = name.getNameAsString();
        Expression part = scope;
        for (int position = depth; position > 0; position--) {
            FieldAccessExpr field = part.asFieldAccessExpr();
            parts[position] = field.getNameAsString();
            part = field.getScope();
        }
        return String.join(".", parts);
    }

    public static Optional<VariableDeclarator> constantField(Expression use, String owner, String name) {
        Optional<TypeDeclaration<?>> type = ProjectDeclarations.of(use).find(owner, use);
        return type.flatMap(declaration -> DeclaredMembers.of(declaration).field(name)
                        .or(() -> LocalTypes.inheritedField(declaration, name)))
                .filter(variable -> variable.getParentNode().orElse(null) instanceof FieldDeclaration field
                        && (field.isStatic() || field.getParentNode().orElse(null)
                        instanceof ClassOrInterfaceDeclaration ownerType && ownerType.isInterface()));
    }
}

package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.List;

/** Контракт базового геттера относится к полю только когда реализация читает именно это поле. */
public final class ValidationAccessors {
    private ValidationAccessors() {
    }

    public static List<MethodDeclaration> forProperty(TypeDeclaration<?> owner, String name) {
        String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        List<MethodDeclaration> declarations = new ArrayList<>();
        for (MethodDeclaration method : owner.getMethodsByName(getter)) {
            if (ValidationContracts.getter(method) && projects(method, name)) {
                declarations.add(method);
            }
        }
        List<TypeDeclaration<?>> parents = ProjectDeclarations.of(owner).ancestors(owner);
        if (parents.isEmpty() || declarations.isEmpty() && !(owner instanceof ClassOrInterfaceDeclaration bean
                && DirectProperties.directGetter(bean, name, getter))) {
            return declarations;
        }
        for (TypeDeclaration<?> parent : parents) {
            for (MethodDeclaration method : parent.getMethodsByName(getter)) {
                if (!method.isPrivate() && ValidationContracts.getter(method)) {
                    declarations.add(method);
                }
            }
        }
        return declarations;
    }

    public static boolean projects(MethodDeclaration method, String name) {
        if (method.getBody().isEmpty()) {
            return true;
        }
        if (method.getBody().orElseThrow().getStatements().size() != 1
                || !method.getBody().orElseThrow().getStatement(0).isReturnStmt()) {
            return false;
        }
        Expression value = method.getBody().orElseThrow().getStatement(0).asReturnStmt()
                .getExpression().map(Nodes::unwrap).orElse(null);
        if (value instanceof MethodCallExpr call && call.getArguments().size() == 1
                && (call.getNameAsString().startsWith("unmodifiable") && LibrarySymbols.on(call, "java.util.Collections")
                || call.getNameAsString().equals("copyOf") && LibrarySymbols.on(call, "java.util.List"))) {
            value = Nodes.unwrap(call.getArgument(0));
        }
        return value != null && (value.isNameExpr() && value.asNameExpr().getNameAsString().equals(name)
                || value.isFieldAccessExpr() && value.asFieldAccessExpr().getScope().isThisExpr()
                && value.asFieldAccessExpr().getNameAsString().equals(name));
    }
}

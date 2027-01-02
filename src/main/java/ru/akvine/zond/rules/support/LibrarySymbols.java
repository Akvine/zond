package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.loaders.StaticMemberImports;

/** Владелец статического метода или поля с учётом статических импортов и локальных имён. */
public final class LibrarySymbols {
    private LibrarySymbols() {
    }

    /** Требует явное имя класса, импорт класса или статический импорт. */
    public static boolean qualified(MethodCallExpr call, String owner) {
        Expression scope = call.getScope().orElse(null);
        if (scope == null || scope.isFieldAccessExpr()) {
            return on(call, owner);
        }
        String name = owner.substring(owner.lastIndexOf('.') + 1);
        return scope.isNameExpr() && scope.asNameExpr().getNameAsString().equals(name)
                && LibraryTypes.imported(call, owner, name) && on(call, owner);
    }

    /** При анализе самой библиотеки её класс доступен как исходник. Сверяем полное имя владельца. */
    public static boolean contract(MethodCallExpr call, String owner) {
        if (qualified(call, owner)) {
            return true;
        }
        MethodDeclaration method = Types.declaration(call).orElse(null);
        if (method != null) {
            return method.isStatic() && method.getParentNode().orElse(null) instanceof TypeDeclaration<?> type
                    && type.getFullyQualifiedName().filter(owner::equals).isPresent();
        }
        Expression scope = call.getScope().orElse(null);
        TypeDeclaration<?> type;
        if (scope == null) {
            type = call.findAncestor(TypeDeclaration.class).orElse(null);
        } else {
            if (!scope.isNameExpr() || LocalTypes.findDeclaration(scope).isPresent()) {
                return false;
            }
            type = ProjectDeclarations.of(call).find(scope.asNameExpr().getNameAsString(), call).orElse(null);
        }
        return type != null && type.getFullyQualifiedName().filter(owner::equals).isPresent()
                && type.getMethodsByName(call.getNameAsString()).stream().anyMatch(candidate -> candidate.isStatic()
                && candidate.getParameters().size() == call.getArguments().size());
    }

    public static boolean on(MethodCallExpr call, String owner) {
        if (call.getScope().isPresent()) {
            return MethodCalls.isStaticCallOn(call, owner);
        }
        return StaticMemberImports.matches(call, owner);
    }

    private static boolean staticImport(Node node, String owner, String name) {
        return node.findCompilationUnit().map(StaticMemberImports::of)
                .filter(imports -> imports.contains(owner, name)).isPresent();
    }

    public static boolean constantOwner(Expression input, String owner) {
        Expression value = LocalTypes.initialExpression(input);
        if (value instanceof FieldAccessExpr field) {
            String type = Nodes.text(field.getScope());
            String simple = owner.substring(owner.lastIndexOf('.') + 1);
            return owner.equals(type) || simple.equals(type) && LocalTypes.findDeclaration(field.getScope()).isEmpty()
                    && LibraryTypes.compatible(field.getScope(), simple, owner);
        }
        return value.isNameExpr() && staticImport(value, owner, value.asNameExpr().getNameAsString())
                && LocalTypes.findDeclaration(value).isEmpty();
    }

    public static String constantName(Expression expression) {
        Expression value = LocalTypes.initialExpression(expression);
        if (value instanceof FieldAccessExpr field) {
            return field.getNameAsString();
        }
        return value.isNameExpr() ? value.asNameExpr().getNameAsString() : "";
    }
}

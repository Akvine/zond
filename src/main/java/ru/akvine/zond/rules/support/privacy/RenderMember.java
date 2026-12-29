package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.List;
import java.util.Optional;

/** Поле и цепочка от фактического типа до места объявления. Для super поиск начинается выше текущего класса. */
public record RenderMember(TypeDeclaration<?> owner, Node declaration, String name, List<TypeDeclaration<?>> lineage) {
    public RenderMember(TypeDeclaration<?> owner, Node declaration, String name) {
        this(owner, declaration, name, List.of(owner));
    }

    public RenderMember inherited(List<TypeDeclaration<?>> classes) {
        return new RenderMember(owner, declaration, name, List.copyOf(classes));
    }

    public static RenderMember parentText(TypeDeclaration<?> owner) {
        return new RenderMember(owner, owner, "toString");
    }

    public int lexicalIndex(Expression input) {
        TypeDeclaration<?> declaring = DiagnosticMethods.enclosing(input).orElse(null);
        for (int i = 0; i < lineage.size(); i++) {
            if (lineage.get(i) == declaring) {
                return i;
            }
        }
        return -1;
    }

    public boolean readsParentField(Expression value) {
        if (!value.isFieldAccessExpr() || !value.asFieldAccessExpr().getScope().isSuperExpr()
                || !value.asFieldAccessExpr().getNameAsString().equals(name)) {
            return false;
        }
        int index = lexicalIndex(value);
        if (index < 0) {
            return false;
        }
        for (int i = index + 1; i < lineage.size(); i++) {
            TypeDeclaration<?> parent = lineage.get(i);
            if (parent.getFieldByName(name).isPresent()) {
                return parent == owner;
            }
        }
        return false;
    }

    public boolean matches(MethodCallExpr method) {
        if (!method.getArguments().isEmpty()) {
            return false;
        }
        Expression scope = method.getScope().orElse(null);
        boolean parent = scope != null && scope.isSuperExpr();
        if (declaration == owner) {
            return parent && method.getNameAsString().equals("toString") && lexicalIndex(method) == 0;
        }
        if (scope != null && !scope.isThisExpr() && !parent || !DiagnosticLabels.name(method).equals(name)) {
            return false;
        }
        int index = lexicalIndex(method);
        return index >= 0 && (!parent || index + 1 < lineage.size());
    }

    public Optional<MethodDeclaration> accessor(MethodCallExpr method) {
        if (lineage.size() == 1 || !matches(method)) {
            return Optional.empty();
        }
        int first = method.getScope().filter(Expression::isSuperExpr).isPresent() ? lexicalIndex(method) + 1 : 0;
        for (int i = first; i < lineage.size(); i++) {
            for (MethodDeclaration candidate : lineage.get(i).getMethodsByName(method.getNameAsString())) {
                if (candidate.getParameters().isEmpty() && !candidate.isStatic() && candidate.getBody().isPresent()) {
                    return Optional.of(candidate);
                }
            }
        }
        return Optional.empty();
    }
}

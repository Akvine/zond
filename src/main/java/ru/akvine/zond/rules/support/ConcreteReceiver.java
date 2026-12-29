package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Optional;

/** Различает объявленный тип ссылки и точный тип созданного объекта. */
public final class ConcreteReceiver {
    private ConcreteReceiver() {
    }

    public static Optional<TypeDeclaration<?>> owner(Expression scope) {
        // Простое имя теряет владельца у внешне похожих OuterA.Item и OuterB.Item.
        String name;
        if (scope.isObjectCreationExpr()) {
            name = scope.asObjectCreationExpr().getType().getNameWithScope();
        } else {
            name = LibraryTypes.declared(scope).flatMap(type -> type.toClassOrInterfaceType())
                    .map(type -> type.getNameWithScope())
                    .orElseGet(() -> LocalTypes.typeOf(scope)
                            .orElseGet(() -> scope.isNameExpr() ? scope.asNameExpr().getNameAsString() : ""));
        }
        return name.isEmpty() ? Optional.empty() : ProjectDeclarations.of(scope).find(name, scope);
    }

    public static Optional<VariableDeclarator> field(FieldAccessExpr value) {
        Expression scope = Nodes.unwrap(value.getScope());
        if (scope.isThisExpr()) {
            return LocalTypes.findField(value, value.getNameAsString());
        }
        return owner(scope).flatMap(type -> DeclaredMembers.of(type).field(value.getNameAsString()));
    }

    public static TypeDeclaration<?> allocatedType(Expression receiver) {
        Expression source = LocalTypes.initialExpression(receiver);
        if (!(source instanceof ObjectCreationExpr creation) || creation.getAnonymousClassBody().isPresent()) {
            return null;
        }
        return ProjectDeclarations.of(source).find(creation.getType().getNameWithScope(), creation).orElse(null);
    }

    /** Перегрузку выбирает компилятор. Во время выполнения ищем только реализацию этой сигнатуры. */
    public static MethodDeclaration implementation(MethodCallExpr site, MethodDeclaration declared) {
        if (site.getScope().isEmpty() || declared.isStatic() || declared.isPrivate()
                || !(declared.getParentNode().orElse(null) instanceof TypeDeclaration<?> base)) {
            return null;
        }
        TypeDeclaration<?> actual = allocatedType(site.getScope().get());
        if (actual == null) {
            return null;
        }
        if (actual == base) {
            return declared.getBody().isPresent() ? declared : null;
        }
        if (ProjectDeclarations.of(actual).ancestors(actual).stream().noneMatch(type -> type == base)) {
            return null;
        }
        MethodDeclaration selected = null;
        for (MethodDeclaration candidate : DeclaredMembers.of(actual).methods(declared.getNameAsString())) {
            if (candidate.isStatic() || candidate.isPrivate() || candidate.getBody().isEmpty()
                    || !candidate.getSignature().equals(declared.getSignature())) {
                continue;
            }
            if (selected != null) {
                return null;
            }
            selected = candidate;
        }
        return selected;
    }
}

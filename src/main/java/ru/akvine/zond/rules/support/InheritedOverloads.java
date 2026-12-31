package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.List;
import java.util.Optional;

/** Уточняет выбор JavaParser, если параметр базового класса известен только у наследника. */
public final class InheritedOverloads {
    private InheritedOverloads() {
    }

    public static Optional<ResolvedMethodDeclaration> refine(MethodCallExpr call, MethodDeclaration selected) {
        if (selected.isStatic() || selected.isPrivate() || call.getTypeArguments().isPresent()
                || !(selected.getParentNode().orElse(null) instanceof TypeDeclaration<?> declaring)
                || !canInheritOverload(declaring)) {
            return Optional.empty();
        }
        try {
            TypeDeclaration<?> receiver = receiver(call);
            if (receiver == null) {
                return Optional.empty();
            }
            List<MethodDeclaration> visible = VisibleMethods.of(receiver, call.getNameAsString());
            if (visible.size() < 2 || visible.size() > 32 || visible.stream().noneMatch(method -> method == selected)) {
                return Optional.empty();
            }
            TypeDeclaration<?> caller = CallOverloads.owner(call);
            if (caller == null || visible.stream().anyMatch(method -> method.isStatic() || method.isPrivate()
                    || !MethodSignatures.visibleFrom(method, caller))) {
                return Optional.empty();
            }
            return InvocationOverloads.select(call, receiver, visible)
                    .filter(method -> method != selected)
                    .map(MethodDeclaration::resolve);
        } catch (RuntimeException | StackOverflowError unavailable) {
            // Отсутствие части classpath не отменяет уже найденный метод.
            return Optional.empty();
        }
    }

    public static boolean canInheritOverload(TypeDeclaration<?> owner) {
        if (owner instanceof ClassOrInterfaceDeclaration type) {
            return !type.getExtendedTypes().isEmpty() || !type.getImplementedTypes().isEmpty()
                    || !type.getTypeParameters().isEmpty();
        }
        return !ProjectDeclarations.declaredParents(owner).isEmpty();
    }

    public static TypeDeclaration<?> receiver(MethodCallExpr call) {
        Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
        if (scope == null || scope.isThisExpr() && scope.asThisExpr().getTypeName().isEmpty()) {
            return CallOverloads.owner(call);
        }
        ClassOrInterfaceType type;
        if (scope.isObjectCreationExpr() && scope.asObjectCreationExpr().getAnonymousClassBody().isEmpty()) {
            type = scope.asObjectCreationExpr().getType();
        } else if (scope.isCastExpr()) {
            type = scope.asCastExpr().getType().toClassOrInterfaceType().orElse(null);
        } else if (scope.isNameExpr() || scope.isFieldAccessExpr()) {
            type = LibraryTypes.declared(scope).flatMap(value -> value.toClassOrInterfaceType()).orElse(null);
        } else {
            return null;
        }
        return type == null ? null : ProjectDeclarations.of(type).find(type.getNameWithScope(), type).orElse(null);
    }
}

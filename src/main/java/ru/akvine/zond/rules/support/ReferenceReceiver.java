package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Optional;

/** Получатель ссылки на метод. В AST выражения Type::m, field::m и box.field::m могут выглядеть как типы. */
public final class ReferenceReceiver {
    private static final int MAX_FIELDS = 8;

    private ReferenceReceiver() {
    }

    public static Optional<TypeDeclaration<?>> owner(MethodReferenceExpr reference, ProjectClasses classes) {
        Expression scope = Nodes.unwrap(reference.getScope());
        if (scope.isThisExpr()) {
            String type = scope.asThisExpr().getTypeName().map(name -> name.asString()).orElse("");
            return type.isEmpty() ? enclosing(reference) : ProjectDeclarations.of(reference).find(type, reference);
        }
        if (scope.isSuperExpr()) {
            return enclosing(reference).filter(TypeDeclaration::isClassOrInterfaceDeclaration)
                    .map(TypeDeclaration::asClassOrInterfaceDeclaration).flatMap(classes::parent)
                    .map(parent -> parent);
        }
        if (scope.isTypeExpr() && scope.asTypeExpr().getType() instanceof ClassOrInterfaceType name) {
            return named(reference, name, classes, 0);
        }
        if (scope.isObjectCreationExpr() && scope.asObjectCreationExpr().getAnonymousClassBody().isEmpty()) {
            return classes.resolveType(scope.asObjectCreationExpr().getType());
        }
        if (scope.isCastExpr()) {
            return written(scope.asCastExpr().getType(), classes);
        }
        Optional<TypeDeclaration<?>> resolved = Types.projectType(scope);
        if (resolved.isPresent()) {
            return resolved.get().getFullyQualifiedName()
                    .flatMap(name -> ProjectDeclarations.of(reference).find(name, reference)).or(() -> resolved);
        }
        if (scope instanceof MethodCallExpr call) {
            TypeDeclaration<?> declaring = call.getScope().isEmpty() || call.getScope().get().isThisExpr()
                    ? enclosing(call).orElse(null) : ConcreteReceiver.owner(call.getScope().get()).orElse(null);
            if (declaring != null) {
                return MethodCalls.findCallee(call, VisibleMethods.of(declaring, call.getNameAsString()))
                        .map(MethodDeclaration::getType).flatMap(type -> written(type, classes));
            }
        }
        if (scope.isFieldAccessExpr()) {
            return ConcreteReceiver.field(scope.asFieldAccessExpr()).flatMap(field -> written(field.getType(), classes));
        }
        return LibraryTypes.declared(scope).flatMap(type -> written(type, classes));
    }

    public static Optional<TypeDeclaration<?>> enclosing(Node node) {
        for (Node owner = node; owner != null; owner = owner.getParentNode().orElse(null)) {
            if (owner instanceof TypeDeclaration<?> type) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }

    public static Optional<TypeDeclaration<?>> written(Type type, ProjectClasses classes) {
        return type.toClassOrInterfaceType().flatMap(classes::resolveType);
    }

    public static Optional<TypeDeclaration<?>> named(MethodReferenceExpr reference, ClassOrInterfaceType name,
                                                      ProjectClasses classes, int depth) {
        if (depth >= MAX_FIELDS) {
            return Optional.empty();
        }
        String id = name.getNameAsString();
        if (name.getScope().isEmpty()) {
            Node variable = LocalTypes.findDeclaration(reference, id).orElse(null);
            if (variable == null) {
                return classes.resolveType(name);
            }
            Type declared = LibraryTypes.declarationType(variable).orElse(null);
            if (declared != null && !declared.isVarType() && !declared.isUnknownType()) {
                return written(declared, classes);
            }
            return Types.projectType(reference.getScope()).or(() -> LocalTypes.declaredType(variable)
                    .flatMap(type -> ProjectDeclarations.of(variable).find(type, variable)));
        }
        Optional<TypeDeclaration<?>> prefix = named(reference, name.getScope().get(), classes, depth + 1);
        if (prefix.isPresent()) {
            TypeDeclaration<?> owner = prefix.get();
            if (owner instanceof EnumDeclaration enumeration && enumeration.getEntries().stream()
                    .anyMatch(entry -> entry.getNameAsString().equals(id))) {
                return prefix;
            }
            if (DeclaredMembers.of(owner).field(id).isPresent()) {
                return DeclaredMembers.of(owner).field(id).flatMap(field -> written(field.getType(), classes));
            }
        }
        return classes.resolveType(name);
    }

    public static boolean jdk(MethodReferenceExpr reference) {
        Expression scope = Nodes.unwrap(reference.getScope());
        if (scope.isTypeExpr() && scope.asTypeExpr().getType() instanceof ClassOrInterfaceType name) {
            if (name.getScope().isEmpty()) {
                Node variable = LocalTypes.findDeclaration(reference, name.getNameAsString()).orElse(null);
                if (variable != null) {
                    return LibraryTypes.declarationType(variable)
                            .filter(type -> Types.isJdkType(type) || InvocationType.known(type) != null).isPresent();
                }
            }
            return Types.isJdkType(name) || InvocationType.known(name) != null;
        }
        return Types.isJdkType(scope);
    }

    public static boolean bound(MethodReferenceExpr reference) {
        Expression scope = Nodes.unwrap(reference.getScope());
        if (scope.isNameExpr()) {
            return LocalTypes.findDeclaration(reference, scope.asNameExpr().getNameAsString()).isPresent();
        }
        if (!scope.isTypeExpr() || !(scope.asTypeExpr().getType() instanceof ClassOrInterfaceType name)) {
            return true;
        }
        ClassOrInterfaceType first = name;
        while (first.getScope().isPresent()) {
            first = first.getScope().get();
        }
        if (LocalTypes.findDeclaration(reference, first.getNameAsString()).isPresent()) {
            return true;
        }
        return name.getScope().flatMap(prefix -> ProjectDeclarations.of(reference)
                .find(prefix.getNameWithScope(), reference)).filter(owner ->
                DeclaredMembers.of(owner).field(name.getNameAsString()).isPresent()
                        || owner instanceof EnumDeclaration enumeration && enumeration.getEntries().stream()
                        .anyMatch(entry -> entry.getNameAsString().equals(name.getNameAsString()))).isPresent();
    }
}

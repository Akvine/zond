package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Связывает репозиторий с сущностью в точке объявления контракта Spring Data. */
public final class RepositoryEntities {
    private RepositoryEntities() {
    }

    public static Optional<ClassOrInterfaceDeclaration> repositoryOf(Expression scope, ProjectClasses classes) {
        Optional<ClassOrInterfaceType> usage = LibraryTypes.declared(scope).flatMap(Type::toClassOrInterfaceType);
        Optional<ClassOrInterfaceDeclaration> declaration = usage.isPresent()
                ? classes.resolve(usage.get())
                : LocalTypes.typeOf(scope).flatMap(classes::find);
        return declaration.filter(ClassOrInterfaceDeclaration::isInterface);
    }

    public static Optional<ClassOrInterfaceDeclaration> entityOf(Expression scope, ProjectClasses classes) {
        Optional<ClassOrInterfaceType> usage = LibraryTypes.declared(scope).flatMap(Type::toClassOrInterfaceType);
        if (usage.isPresent() && entityContract(usage.get())) {
            return argument(usage.get(), 0, Map.of()).flatMap(classes::resolve).filter(type -> !type.isInterface());
        }
        return repositoryOf(scope, classes).flatMap(repository ->
                resolve(repository, usage.map(type -> bind(type, repository, Map.of())).orElse(Map.of()), classes));
    }

    public static Optional<ClassOrInterfaceDeclaration> entityOf(
            ClassOrInterfaceDeclaration repository, ProjectClasses classes) {
        return resolve(repository, Map.of(), classes);
    }

    public static boolean entityContract(ClassOrInterfaceType usage) {
        return SpringDataTypes.contract(usage)
                || LibraryTypes.compatible(usage, "org.springframework.data.jpa.repository.JpaSpecificationExecutor");
    }

    private static Optional<ClassOrInterfaceDeclaration> resolve(ClassOrInterfaceDeclaration repository,
            Map<String, ClassOrInterfaceType> bindings, ProjectClasses classes) {
        Set<ClassOrInterfaceDeclaration> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Level> queue = new ArrayList<>();
        queue.add(new Level(repository, bindings));
        Optional<ClassOrInterfaceDeclaration> fallback = Optional.empty();
        for (int i = 0; i < queue.size(); i++) {
            Level level = queue.get(i);
            if (!visited.add(level.declaration())) {
                continue;
            }
            for (ClassOrInterfaceType parent : level.declaration().getExtendedTypes()) {
                if (entityContract(parent)) {
                    return argument(parent, 0, level.bindings()).flatMap(classes::resolve)
                            .filter(type -> !type.isInterface());
                }
                ClassOrInterfaceDeclaration next = classes.resolve(parent).orElse(null);
                if (next != null && next.isInterface()) {
                    queue.add(new Level(next, bind(parent, next, level.bindings())));
                } else if (fallback.isEmpty() && parent.getNameAsString().endsWith("Repository")) {
                    fallback = argument(parent, 0, level.bindings()).flatMap(classes::resolve)
                            .filter(type -> !type.isInterface() && Annotations.hasAny(type, Set.of("Entity", "Document")));
                }
            }
        }
        return fallback;
    }

    private static Map<String, ClassOrInterfaceType> bind(ClassOrInterfaceType usage,
            ClassOrInterfaceDeclaration target, Map<String, ClassOrInterfaceType> inherited) {
        if (target.getTypeParameters().isEmpty()) {
            return Map.of();
        }
        Map<String, ClassOrInterfaceType> bindings = new HashMap<>();
        for (int index = 0; index < target.getTypeParameters().size(); index++) {
            String name = target.getTypeParameter(index).getNameAsString();
            argument(usage, index, inherited).ifPresent(value -> bindings.put(name, value));
        }
        return bindings;
    }

    private static Optional<ClassOrInterfaceType> argument(ClassOrInterfaceType usage, int index,
            Map<String, ClassOrInterfaceType> bindings) {
        return LibraryTypes.argument(usage, index).flatMap(Type::toClassOrInterfaceType)
                .map(type -> type.getScope().isPresent() ? type : bindings.getOrDefault(type.getNameAsString(), type));
    }

    public record Level(ClassOrInterfaceDeclaration declaration, Map<String, ClassOrInterfaceType> bindings) {
    }
}

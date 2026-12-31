package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.AccessSpecifier;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.resolution.MethodUsage;
import com.github.javaparser.resolution.types.ResolvedReferenceType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/** Методы, унаследованные от класса, могут выполнять контракт интерфейса только у его потомков. */
public final class InheritedContracts {
    private final ProjectClasses classes;
    private final Set<MethodDeclaration> implementations = Collections.newSetFromMap(new IdentityHashMap<>());
    private final LibrarySignatures signatures = new LibrarySignatures();

    private InheritedContracts(ProjectClasses classes) {
        this.classes = classes;
    }

    public static Set<MethodDeclaration> implementations(ProjectClasses classes, Set<TypeDeclaration<?>> reachable) {
        InheritedContracts contracts = new InheritedContracts(classes);
        for (TypeDeclaration<?> type : reachable) {
            if (type instanceof ClassOrInterfaceDeclaration child && !child.isInterface()
                    && !child.getImplementedTypes().isEmpty() && !child.getExtendedTypes().isEmpty()) {
                contracts.collect(child);
            }
        }
        return contracts.implementations;
    }

    private void collect(ClassOrInterfaceDeclaration child) {
        List<ClassOrInterfaceDeclaration> hierarchy = new ArrayList<>();
        Set<ClassOrInterfaceDeclaration> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        ClassOrInterfaceDeclaration current = child;
        while (current != null && visited.add(current)) {
            hierarchy.add(current);
            current = classes.parent(current).orElse(null);
        }
        if (hierarchy.size() < 2) {
            return;
        }
        Set<ClassOrInterfaceDeclaration> interfaces = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ClassOrInterfaceType reference : child.getImplementedTypes()) {
            collectInterface(reference, hierarchy, interfaces);
        }
    }

    private void collectInterface(ClassOrInterfaceType reference, List<ClassOrInterfaceDeclaration> hierarchy,
                                  Set<ClassOrInterfaceDeclaration> interfaces) {
        ClassOrInterfaceDeclaration contract = classes.resolve(reference).orElse(null);
        if (contract == null) {
            collectLibraryContract(reference, hierarchy);
            return;
        }
        if (!contract.isInterface() || !interfaces.add(contract)) {
            return;
        }
        for (MethodDeclaration declaration : contract.getMethods()) {
            select(hierarchy, declaration.getNameAsString(),
                    candidate -> MethodSignatures.overridesIn(candidate, declaration, hierarchy.getFirst()));
        }
        for (ClassOrInterfaceType parent : contract.getExtendedTypes()) {
            collectInterface(parent, hierarchy, interfaces);
        }
    }

    // Вызов через интерфейс выбирает ближайшую реализацию. Собственное override скрывает метод предка.
    private void select(List<ClassOrInterfaceDeclaration> hierarchy, String name, Predicate<MethodDeclaration> matches) {
        for (ClassOrInterfaceDeclaration owner : hierarchy) {
            List<MethodDeclaration> candidates = owner.getMethodsByName(name).stream()
                    .filter(method -> method.isPublic() && !method.isStatic())
                    .filter(matches).toList();
            if (!candidates.isEmpty()) {
                if (owner != hierarchy.getFirst() && candidates.size() == 1) {
                    implementations.add(candidates.getFirst());
                }
                return;
            }
        }
    }

    private void collectLibraryContract(ClassOrInterfaceType reference, List<ClassOrInterfaceDeclaration> hierarchy) {
        try {
            Optional<ResolvedReferenceType> resolved = signatures.resolve(reference);
            if (resolved.isEmpty()) {
                return;
            }
            collectMethods(resolved.get(), hierarchy);
            for (ResolvedReferenceType parent : resolved.get().getAllInterfacesAncestors()) {
                collectMethods(parent, hierarchy);
            }
        } catch (RuntimeException | LinkageError | StackOverflowError unavailable) {
            // Отсутствие транзитивной зависимости не даёт оснований скрывать одноимённые методы.
        }
    }

    private void collectMethods(ResolvedReferenceType contract, List<ClassOrInterfaceDeclaration> hierarchy) {
        for (MethodUsage signature : contract.getDeclaredMethods()) {
            if (!signature.getDeclaration().isStatic()
                    && signature.getDeclaration().accessSpecifier() == AccessSpecifier.PUBLIC) {
                select(hierarchy, signature.getName(),
                        candidate -> LibrarySignatures.compatible(candidate, signature, contract, hierarchy.getFirst()));
            }
        }
    }
}

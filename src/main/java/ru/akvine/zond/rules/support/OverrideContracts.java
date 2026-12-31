package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Сигнатуры, которые нельзя удалить из реализации, пока существует контракт предка. */
public final class OverrideContracts {
    private final ProjectClasses classes;
    private final PlatformContracts platform = new PlatformContracts();
    private final Set<MethodDeclaration> overrides = Collections.newSetFromMap(new IdentityHashMap<>());

    public OverrideContracts(ProjectClasses classes) {
        this.classes = classes;
    }

    public static Set<MethodDeclaration> find(ProjectClasses classes, Set<TypeDeclaration<?>> reachable) {
        OverrideContracts contracts = new OverrideContracts(classes);
        for (TypeDeclaration<?> receiver : reachable) {
            contracts.collect(receiver);
        }
        return Collections.unmodifiableSet(contracts.overrides);
    }

    public void collect(TypeDeclaration<?> receiver) {
        List<ClassOrInterfaceType> parents = ProjectDeclarations.declaredParents(receiver);
        if (parents.isEmpty()) {
            return;
        }
        List<MethodDeclaration> candidates = receiver.getMethods().stream()
                .filter(method -> !method.isPrivate() && !method.isStatic()).toList();
        if (candidates.isEmpty()) {
            return;
        }
        Set<TypeDeclaration<?>> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        visited.add(receiver);
        ArrayDeque<ClassOrInterfaceType> queue = new ArrayDeque<>(parents);
        while (!queue.isEmpty()) {
            ClassOrInterfaceType reference = queue.removeFirst();
            TypeDeclaration<?> parent = classes.resolve(reference).orElse(null);
            if (parent == null) {
                for (MethodDeclaration method : candidates) {
                    if (!overrides.contains(method) && platform.mayOverride(reference, receiver, method)) {
                        overrides.add(method);
                    }
                }
            } else if (visited.add(parent)) {
                collectFrom(receiver, candidates, parent);
                queue.addAll(ProjectDeclarations.declaredParents(parent));
            }
        }
    }

    public void collectFrom(TypeDeclaration<?> receiver, List<MethodDeclaration> candidates,
                            TypeDeclaration<?> parent) {
        DeclaredMembers members = DeclaredMembers.of(parent);
        for (MethodDeclaration method : candidates) {
            if (overrides.contains(method)) {
                continue;
            }
            for (MethodDeclaration contract : members.methods(method.getNameAsString())) {
                if (MethodSignatures.visibleFrom(contract, receiver)
                        && MethodSignatures.overridesIn(method, contract, receiver)) {
                    overrides.add(method);
                    break;
                }
            }
        }
    }
}

package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Единый индекс наследования для графа вызовов и ссылок на методы. У каждого узла свой файл и модуль. */
public final class ProjectHierarchy {
    private final Map<TypeDeclaration<?>, List<TypeDeclaration<?>>> children = new IdentityHashMap<>();

    public ProjectHierarchy(ProjectClasses classes, List<SourceFile> sources) {
        for (SourceFile source : sources) {
            for (TypeDeclaration<?> type : source.nodesOf(TypeDeclaration.class)) {
                for (ClassOrInterfaceType parent : ProjectDeclarations.declaredParents(type)) {
                    classes.resolve(parent).ifPresent(declaration ->
                            children.computeIfAbsent(declaration, key -> new ArrayList<>()).add(type));
                }
            }
        }
        children.replaceAll((parent, types) -> List.copyOf(types));
    }

    public List<TypeDeclaration<?>> children(TypeDeclaration<?> parent) {
        return children.getOrDefault(parent, List.of());
    }

    public List<MethodDeclaration> implementations(TypeDeclaration<?> receiver, MethodDeclaration contract) {
        return implementations(receiver, contract, null);
    }

    public List<MethodDeclaration> implementations(TypeDeclaration<?> receiver, MethodDeclaration contract,
                                                    TypeDeclaration<?> constraint) {
        if (contract.isStatic() || contract.isPrivate()) {
            return List.of();
        }
        boolean declaredHere = contract.getParentNode().orElse(null) == receiver;
        if (declaredHere && children(receiver).isEmpty()) {
            return List.of();
        }
        List<MethodDeclaration> results = new ArrayList<>();
        Set<MethodDeclaration> added = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<TypeDeclaration<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<TypeDeclaration<?>> queue = new ArrayDeque<>();
        queue.add(receiver);
        while (!queue.isEmpty()) {
            TypeDeclaration<?> type = queue.removeFirst();
            if (!seen.add(type)) {
                continue;
            }
            if ((type != receiver || !declaredHere) && satisfies(type, constraint)) {
                for (MethodDeclaration method : candidates(type, contract)) {
                    if (method != contract && method.getBody().isPresent()
                            && MethodSignatures.overridesIn(method, contract, type) && added.add(method)) {
                        results.add(method);
                    }
                }
            }
            queue.addAll(children(type));
        }
        return results;
    }

    public static boolean satisfies(TypeDeclaration<?> type, TypeDeclaration<?> constraint) {
        return constraint == null || type == constraint
                || ProjectDeclarations.of(type).ancestors(type).stream().anyMatch(parent -> parent == constraint);
    }

    /** Base может реализовать метод, хотя implements записан только у его дочернего класса. */
    public static List<MethodDeclaration> candidates(TypeDeclaration<?> type, MethodDeclaration contract) {
        String name = contract.getNameAsString();
        if (type instanceof ClassOrInterfaceDeclaration child && !child.isInterface()
                && !child.getExtendedTypes().isEmpty()
                && contract.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration base && base.isInterface()) {
            return VisibleMethods.of(child, name);
        }
        return DeclaredMembers.of(type).methods(name);
    }
}

package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.loaders.ProjectSubtypes;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Связывает метод порта с реализацией. Не выбирает произвольный адаптер, когда их несколько. */
public final class QueryTargets {
    private static final int MAX_TYPES = 48;

    private QueryTargets() {
    }

    public static MethodDeclaration method(MethodCallExpr call, TypeDeclaration<?> owner) {
        MethodDeclaration declared = Types.declaration(call)
                .orElseGet(() -> owner == null ? null : MethodCalls.findCallee(call, owner).orElse(null));
        if (declared != null && declared.getBody().isEmpty() && owner != null && Queries.find(declared).isEmpty()
                && !SpringDataTypes.repository(owner)) {
            MethodDeclaration implementation = implementation(owner, declared);
            if (implementation != null) {
                return implementation;
            }
        }
        return declared;
    }

    public static MethodDeclaration implementation(TypeDeclaration<?> owner, MethodDeclaration declared) {
        CompilationUnit unit = owner.findCompilationUnit().orElse(null);
        if (unit == null) {
            return null;
        }
        ProjectSubtypes subtypes = ProjectSubtypes.of(unit);
        Set<TypeDeclaration<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<TypeDeclaration<?>> queue = new ArrayDeque<>();
        queue.add(owner);
        seen.add(owner);
        MethodDeclaration found = null;
        while (!queue.isEmpty()) {
            TypeDeclaration<?> parent = queue.removeFirst();
            for (TypeDeclaration<?> child : subtypes.directSubtypes(parent.getNameAsString())) {
                if (seen.contains(child) || ProjectDeclarations.of(child).parents(child).stream().noneMatch(type -> type == parent)) {
                    continue;
                }
                if (seen.size() >= MAX_TYPES) {
                    return null;
                }
                seen.add(child);
                queue.addLast(child);
                for (MethodDeclaration candidate : child.getMethodsByName(declared.getNameAsString())) {
                    if (candidate.getBody().isEmpty() || !MethodSignatures.overrides(candidate, declared)) {
                        continue;
                    }
                    if (found != null) {
                        return null;
                    }
                    found = candidate;
                }
            }
        }
        return found;
    }
}

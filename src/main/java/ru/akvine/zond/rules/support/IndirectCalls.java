package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.models.SourceFile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Обратный индекс ссылок и вызовов конструкторов. Разрешаем только запрошенные имена в пределах одного модуля. */
public final class IndirectCalls {
    private static final PerSources<IndirectCalls> CACHE = new PerSources<>();
    private final List<SourceFile> sources;
    private final ProjectClasses classes;
    private final Map<String, List<MethodReferenceExpr>> pendingReferences = new HashMap<>();
    private final Map<String, List<ObjectCreationExpr>> pendingCreations = new HashMap<>();
    private final Map<MethodDeclaration, List<MethodReferenceExpr>> references = new IdentityHashMap<>();
    private final Map<ConstructorDeclaration, List<ObjectCreationExpr>> creations = new IdentityHashMap<>();
    private boolean indexedReferences;
    private boolean indexedCreations;

    public static IndirectCalls of(List<SourceFile> sources) {
        return CACHE.get(sources, IndirectCalls::new);
    }

    public IndirectCalls(List<SourceFile> sources) {
        this.sources = sources;
        classes = ProjectClasses.of(sources);
    }

    public synchronized List<MethodReferenceExpr> referencesTo(MethodDeclaration method) {
        if (!indexedReferences) {
            for (SourceFile source : sources) {
                for (MethodReferenceExpr reference : source.nodesOf(MethodReferenceExpr.class)) {
                    pendingReferences.computeIfAbsent(reference.getIdentifier(), ignored -> new ArrayList<>()).add(reference);
                }
            }
            indexedReferences = true;
        }
        List<MethodReferenceExpr> candidates = pendingReferences.remove(method.getNameAsString());
        if (candidates != null) {
            for (MethodReferenceExpr reference : candidates) {
                List<MethodDeclaration> targets = MethodReferences.targets(reference, classes);
                if (targets.size() == 1) {
                    references.computeIfAbsent(targets.getFirst(), ignored -> new ArrayList<>()).add(reference);
                }
            }
        }
        return List.copyOf(references.getOrDefault(method, List.of()));
    }

    public synchronized List<ObjectCreationExpr> creationsOf(ConstructorDeclaration constructor) {
        if (!indexedCreations) {
            for (SourceFile source : sources) {
                for (ObjectCreationExpr creation : source.nodesOf(ObjectCreationExpr.class)) {
                    if (!creation.getArguments().isEmpty() && creation.getAnonymousClassBody().isEmpty()) {
                        String name = creation.getType().getNameAsString();
                        pendingCreations.computeIfAbsent(name, ignored -> new ArrayList<>()).add(creation);
                    }
                }
            }
            indexedCreations = true;
        }
        List<ObjectCreationExpr> candidates = pendingCreations.remove(constructor.getNameAsString());
        if (candidates != null) {
            for (ObjectCreationExpr creation : candidates) {
                TypeDeclaration<?> owner = classes.resolveType(creation.getType()).orElse(null);
                if (owner == null) {
                    continue;
                }
                ConstructorSelection.choose(owner.getConstructors(), creation.getArguments())
                        .ifPresent(target -> creations.computeIfAbsent(target, ignored -> new ArrayList<>()).add(creation));
            }
        }
        return List.copyOf(creations.getOrDefault(constructor, List.of()));
    }
}

package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Выбирает реализацию на текущем экземпляре. Явный super пропускает реализации самого класса. */
public final class SelfDispatch {
    private SelfDispatch() {
    }

    public static List<MethodDeclaration> overloads(ClassOrInterfaceDeclaration owner, String name, Expression scope) {
        SuperExpr parent = scope instanceof SuperExpr expression ? expression : null;
        List<MethodDeclaration> local = parent == null ? DeclaredMembers.of(owner).methods(name) : List.of();
        List<TypeDeclaration<?>> ancestors = ProjectDeclarations.of(owner).ancestors(owner);
        if (ancestors.isEmpty()) {
            return local;
        }
        List<MethodDeclaration> visible = new ArrayList<>(local);
        String qualifier = parent == null ? "" : parent.getTypeName().map(n -> n.getIdentifier()).orElse("");
        for (TypeDeclaration<?> ancestor : ancestors) {
            if (!qualifier.isEmpty() && !qualifier.equals(ancestor.getNameAsString())) {
                continue;
            }
            for (MethodDeclaration candidate : DeclaredMembers.of(ancestor).methods(name)) {
                if (inherited(candidate, owner) && visible.stream()
                        .noneMatch(method -> MethodSignatures.overridesIn(method, candidate, owner))) {
                    visible.add(candidate);
                }
            }
        }
        return visible;
    }

    public static boolean inherited(MethodDeclaration method, ClassOrInterfaceDeclaration receiver) {
        return !method.isPrivate() && !method.isStatic() && method.getBody().isPresent()
                && MethodSignatures.visibleFrom(method, receiver);
    }

    public static Optional<MethodDeclaration> resolve(ClassOrInterfaceDeclaration owner, MethodCallExpr call) {
        Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
        List<MethodDeclaration> candidates = overloads(owner, call.getNameAsString(), scope);
        Optional<MethodDeclaration> declaration = Types.declaration(call);
        if (declaration.isPresent()) {
            MethodDeclaration declared = declaration.get();
            Optional<String> location = MethodCalls.location(declared);
            return candidates.stream().filter(method -> method == declared
                    || location.isPresent() && location.equals(MethodCalls.location(method))
                    || MethodSignatures.overridesIn(method, declared, owner)).findFirst();
        }
        if (Types.isLibraryCall(call)) {
            return Optional.empty();
        }
        List<MethodDeclaration> matching = candidates.stream().filter(method -> MethodCalls.matches(method, call)).toList();
        return MethodCalls.selectOverload(call, matching);
    }
}

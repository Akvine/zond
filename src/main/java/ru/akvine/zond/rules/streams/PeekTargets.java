package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.ConstructorSelection;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.List;

/** Разрешение специальных вызовов, у которых нет обычного ребра в графе методов. */
public final class PeekTargets {
    private final ProjectClasses classes;

    public PeekTargets(ProjectClasses classes) {
        this.classes = classes;
    }

    public MethodDeclaration anonymous(MethodCallExpr call, ObjectCreationExpr instance) {
        if (instance.getAnonymousClassBody().isEmpty()) {
            return null;
        }
        List<MethodDeclaration> overloads = instance.getAnonymousClassBody().orElseThrow().stream()
                .filter(MethodDeclaration.class::isInstance)
                .map(MethodDeclaration.class::cast)
                .filter(method -> MethodCalls.matches(method, call))
                .toList();
        return MethodCalls.selectOverload(call, overloads).orElse(null);
    }

    public ConstructorDeclaration referenceConstructor(MethodReferenceExpr reference) {
        ClassOrInterfaceDeclaration owner = reference.getScope().toTypeExpr()
                .flatMap(scope -> scope.getType().toClassOrInterfaceType())
                .flatMap(classes::resolve)
                .or(() -> MethodReferences.ownerOf(reference, classes)).orElse(null);
        if (owner == null) {
            return null;
        }
        List<ConstructorDeclaration> candidates = owner.getConstructors().stream()
                .filter(constructor -> constructor.getParameters().size() == 1 && !constructor.getParameter(0).isVarArgs())
                .toList();
        return candidates.size() == 1 ? candidates.getFirst() : null;
    }

    public List<MethodDeclaration> referenceMethods(MethodReferenceExpr reference) {
        String type = MethodReferences.scopeType(reference).orElse("");
        List<MethodDeclaration> targets = MethodReferences.targets(reference, classes);
        if (targets.isEmpty() && !type.isEmpty()
                && ProjectDeclarations.of(reference).find(type, reference).orElse(null)
                instanceof ClassOrInterfaceDeclaration declared) {
            targets = MethodReferences.declarations(reference, declared);
        }
        return targets;
    }

    // Рёбра CallGraph исходят из методов. В конструкторе выбираем цель по объявлению получателя.
    public List<MethodDeclaration> constructorTargets(ConstructorDeclaration owner, MethodCallExpr call,
                                                      Expression receiver) {
        Node declared = receiver == null || receiver.isThisExpr()
                ? owner.getParentNode().orElse(null) : LocalTypes.findDeclaration(receiver).orElse(null);
        if (declared instanceof NodeWithType<?, ?> variable) {
            declared = variable.getType().toClassOrInterfaceType().flatMap(classes::resolveType).orElse(null);
        }
        if (declared instanceof TypeDeclaration<?> type) {
            return MethodCalls.findCallee(call, type).stream().toList();
        }
        return List.of();
    }

    public ConstructorDeclaration constructor(ObjectCreationExpr creation) {
        ClassOrInterfaceDeclaration type = classes.resolve(creation.getType())
                .orElseGet(() -> ProjectDeclarations.of(creation).find(creation.getType().getNameAsString(), creation)
                        .filter(ClassOrInterfaceDeclaration.class::isInstance)
                        .map(ClassOrInterfaceDeclaration.class::cast).orElse(null));
        if (type == null) {
            return null;
        }
        return ConstructorSelection.choose(type.getConstructors(), creation.getArguments()).orElse(null);
    }
}

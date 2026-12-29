package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.loaders.TypeImports;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Optional;
import java.util.Set;

/** Сопоставление объявления метода предка с реализацией, в том числе без classpath проекта. */
@UtilityClass
public class MethodSignatures {
    public static boolean acceptsArity(MethodDeclaration method, int count) {
        return count < 0 || count == method.getParameters().size()
                || method.getParameters().getLast().filter(Parameter::isVarArgs).isPresent()
                        && count >= method.getParameters().size() - 1;
    }

    /** Ищет сигнатуру, которую нельзя изменить в одной реализации без изменения контракта. */
    public boolean inherited(MethodDeclaration method) {
        if (method.isPrivate() || method.isStatic()
                || !(method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)) {
            return false;
        }
        for (TypeDeclaration<?> parent : ProjectDeclarations.of(owner).ancestors(owner)) {
            for (MethodDeclaration declaration : parent.getMethodsByName(method.getNameAsString())) {
                if (visibleFrom(declaration, owner) && overrides(method, declaration) && knownBindings(method, declaration)) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean visibleFrom(MethodDeclaration parent, TypeDeclaration<?> child) {
        return parent.isPublic() || parent.isProtected()
                || parent.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type && type.isInterface()
                || parent.findCompilationUnit().map(TypeImports::of).map(TypeImports::packageName)
                        .equals(child.findCompilationUnit().map(TypeImports::of).map(TypeImports::packageName));
    }

    private boolean knownBindings(MethodDeclaration method, MethodDeclaration declared) {
        for (int i = 0; i < declared.getParameters().size(); i++) {
            Type expected = declared.getParameter(i).getType().getElementType();
            Parameter actual = method.getParameter(i);
            if (ElementTypes.isTypeVariable(expected) && !ElementTypes.isTypeVariable(actual.getType().getElementType())
                    && binding(expected, actual).filter(type -> !ElementTypes.isTypeVariable(type.getElementType())).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    public boolean overrides(MethodDeclaration method, MethodDeclaration declared) {
        Node owner = method.getParentNode().orElse(null);
        return overridesIn(method, declared, owner instanceof TypeDeclaration<?> type ? type : null);
    }

    /** Реализация может находиться в базовом классе, а подстановка параметров — в его наследнике. */
    public boolean overridesIn(MethodDeclaration method, MethodDeclaration declared, TypeDeclaration<?> receiver) {
        if (method.isStatic() || method.isPrivate() || declared.isStatic() || declared.isPrivate()
                || !method.getNameAsString().equals(declared.getNameAsString())
                || method.getParameters().size() != declared.getParameters().size()) {
            return false;
        }
        for (int i = 0; i < method.getParameters().size(); i++) {
            if (!sameParameter(method.getParameter(i), declared.getParameter(i), receiver)) {
                return false;
            }
        }
        return true;
    }

    private boolean sameParameter(Parameter actual, Parameter declared, TypeDeclaration<?> receiver) {
        Type expected = declared.getType().getElementType();
        int dimensions = dimensions(declared);
        if (ElementTypes.isTypeVariable(expected)) {
            // Port<T>.send(T) и Writer implements Port<Long>: сравниваем с Long. Если подстановка неизвестна,
            // не отбрасываем возможную реализацию только из-за написания переменной типа.
            Optional<Type> bound = binding(expected, receiver);
            if (bound.isEmpty() || ElementTypes.isTypeVariable(bound.get().getElementType())) {
                return true;
            }
            dimensions += bound.get().getArrayLevel();
            expected = bound.get().getElementType();
        }
        Type provided = parameterElement(actual, receiver);
        if (dimensions != dimensions(actual) + provided.getArrayLevel()
                || !LocalTypes.typeName(expected).equals(LocalTypes.typeName(provided.getElementType()))) {
            return false;
        }
        provided = provided.getElementType();
        if (!expected.isClassOrInterfaceType()) {
            return true;
        }
        Optional<String> first = qualifiedName(expected.asClassOrInterfaceType());
        Optional<String> second = qualifiedName(provided.asClassOrInterfaceType());
        return first.isEmpty() || second.isEmpty() || first.equals(second);
    }

    // String... и String[] задают одну сигнатуру.
    private int dimensions(Parameter parameter) {
        return parameter.getType().getArrayLevel() + (parameter.isVarArgs() ? 1 : 0);
    }

    public Optional<String> qualifiedName(ClassOrInterfaceType type) {
        String name = type.getNameWithScope();
        if (type.getScope().isPresent()) {
            return ProjectDeclarations.of(type).find(name, type).flatMap(TypeDeclaration::getFullyQualifiedName)
                    .or(() -> Optional.of(name));
        }
        return type.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .filter(item -> !item.isAsterisk() && !item.isStatic() && item.getName().getIdentifier().equals(name))
                .map(item -> item.getNameAsString()).findFirst()
                .or(() -> ProjectDeclarations.of(type).find(name, type).flatMap(TypeDeclaration::getFullyQualifiedName));
    }

    private Optional<Type> binding(Type variable, Parameter actual) {
        Node child = actual.getParentNode().flatMap(Node::getParentNode).orElse(null);
        return child instanceof TypeDeclaration<?> type ? binding(variable, type) : Optional.empty();
    }

    public Type parameterElement(Parameter parameter, TypeDeclaration<?> receiver) {
        Type element = parameter.getType().getElementType();
        return ElementTypes.isTypeVariable(element) ? binding(element, receiver).orElse(element) : element;
    }

    private Optional<Type> binding(Type variable, TypeDeclaration<?> receiver) {
        if (receiver == null) {
            return Optional.empty();
        }
        String name = LocalTypes.typeName(variable);
        MethodDeclaration declared = variable.findAncestor(MethodDeclaration.class).orElseThrow();
        if (declared.getTypeParameters().stream().anyMatch(type -> type.getNameAsString().equals(name))
                || !(declared.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration parent)) {
            return Optional.empty();
        }
        return binding(receiver, parent, name, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private Optional<Type> binding(TypeDeclaration<?> child, ClassOrInterfaceDeclaration target, String name,
                                   Set<TypeDeclaration<?>> visited) {
        if (!visited.add(child)) {
            return Optional.empty();
        }
        for (ClassOrInterfaceType reference : ProjectDeclarations.declaredParents(child)) {
            if (!(ProjectDeclarations.of(child).find(reference.getNameWithScope(), child).orElse(null)
                    instanceof ClassOrInterfaceDeclaration parent)) {
                continue;
            }
            if (parent == target) {
                return substitute(parent, reference, name);
            }
            Optional<Type> inherited = binding(parent, target, name, visited);
            if (inherited.isPresent()) {
                // Writer implements Base<Long>, Base<U> extends Port<U>: U заменяем на Long.
                Type type = inherited.get();
                return ElementTypes.isTypeVariable(type)
                        ? substitute(parent, reference, LocalTypes.typeName(type))
                        : inherited;
            }
        }
        return Optional.empty();
    }

    private Optional<Type> substitute(ClassOrInterfaceDeclaration parent, ClassOrInterfaceType reference, String name) {
        for (int i = 0; i < parent.getTypeParameters().size(); i++) {
            if (parent.getTypeParameter(i).getNameAsString().equals(name)) {
                int index = i;
                return reference.getTypeArguments().filter(args -> index < args.size()).map(args -> args.get(index));
            }
        }
        return Optional.empty();
    }
}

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

    /** Размерность включает массивы в объявлении, аргументе типа и развёрнутом varargs. */
    public record ParameterType(Type element, int dimensions) {
        public static ParameterType of(Type type) {
            return new ParameterType(type.getElementType(), type.getArrayLevel());
        }

        public ParameterType withArrays(int extra) {
            return extra == 0 ? this : new ParameterType(element, dimensions + extra);
        }

        public boolean unresolved() {
            return ElementTypes.isTypeVariable(element);
        }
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
                    && binding(expected, actual).filter(type -> !type.unresolved()).isEmpty()) {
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
        ParameterType inherited = parameterType(declared, receiver);
        if (inherited.unresolved()) {
            // При неполном classpath не отвергаем возможную реализацию только по имени переменной типа.
            return true;
        }
        ParameterType implementation = parameterType(actual, receiver);
        Type expected = inherited.element();
        Type provided = implementation.element();
        if (inherited.dimensions() != implementation.dimensions()
                || !LocalTypes.typeName(expected).equals(LocalTypes.typeName(provided))) {
            return false;
        }
        if (!expected.isClassOrInterfaceType() || !provided.isClassOrInterfaceType()) {
            return true;
        }
        Optional<String> first = qualifiedName(expected.asClassOrInterfaceType());
        Optional<String> second = qualifiedName(provided.asClassOrInterfaceType());
        return first.isEmpty() || second.isEmpty() || first.equals(second);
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

    public Optional<ParameterType> binding(Type variable, Parameter actual) {
        Node child = actual.getParentNode().flatMap(Node::getParentNode).orElse(null);
        return child instanceof TypeDeclaration<?> type ? binding(variable, type) : Optional.empty();
    }

    public ParameterType parameterType(Parameter parameter, TypeDeclaration<?> receiver) {
        Type declared = parameter.getType();
        Type element = declared.getElementType();
        int dimensions = declared.getArrayLevel() + (parameter.isVarArgs() ? 1 : 0);
        if (ElementTypes.isTypeVariable(element)) {
            Optional<ParameterType> bound = binding(element, receiver);
            if (bound.isPresent()) {
                return bound.get().withArrays(dimensions);
            }
        }
        return new ParameterType(element, dimensions);
    }

    public Optional<ParameterType> binding(Type variable, TypeDeclaration<?> receiver) {
        if (receiver == null) {
            return Optional.empty();
        }
        String name = LocalTypes.typeName(variable);
        MethodDeclaration declared = variable.findAncestor(MethodDeclaration.class).orElse(null);
        if (declared == null || declared.getTypeParameters().stream().anyMatch(type -> type.getNameAsString().equals(name))
                || !(declared.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration parent)) {
            return Optional.empty();
        }
        return binding(receiver, parent, name, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    public Optional<ParameterType> binding(TypeDeclaration<?> child, ClassOrInterfaceDeclaration target, String name,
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
            Optional<ParameterType> inherited = binding(parent, target, name, visited);
            if (inherited.isPresent()) {
                // Writer implements Base<Long>, Base<U> extends Port<U>: U заменяем на Long.
                ParameterType type = inherited.get();
                if (type.unresolved()) {
                    return substitute(parent, reference, LocalTypes.typeName(type.element()))
                            .map(value -> value.withArrays(type.dimensions()));
                }
                return inherited;
            }
        }
        return Optional.empty();
    }

    public Optional<ParameterType> substitute(ClassOrInterfaceDeclaration parent, ClassOrInterfaceType reference, String name) {
        for (int i = 0; i < parent.getTypeParameters().size(); i++) {
            if (parent.getTypeParameter(i).getNameAsString().equals(name)) {
                int index = i;
                return reference.getTypeArguments().filter(args -> index < args.size())
                        .map(args -> ParameterType.of(args.get(index)));
            }
        }
        return Optional.empty();
    }
}

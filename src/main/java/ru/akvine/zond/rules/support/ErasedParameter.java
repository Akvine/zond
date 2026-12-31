package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.TypeParameter;

/** Один параметр после стирания, с учётом массива и различий между одноимёнными типами. */
public record ErasedParameter(String name, String qualified, int dimensions) {
    public static ErasedParameter of(Type type, boolean varargs) {
        Type base = type.getElementType();
        int dimensions = type.getArrayLevel() + (varargs ? 1 : 0);
        if (base.isClassOrInterfaceType()) {
            String simple = base.asClassOrInterfaceType().getNameAsString();
            if (base.asClassOrInterfaceType().getScope().isEmpty()) {
                TypeParameter parameter = LibraryTypes.parameter(base, simple).orElse(null);
                if (parameter != null) {
                    if (parameter.getTypeBound().isEmpty()) {
                        return new ErasedParameter("Object", "java.lang.Object", dimensions);
                    }
                    base = parameter.getTypeBound().get(0);
                }
            }
            String qualified = MethodSignatures.qualifiedName(base.asClassOrInterfaceType()).orElse("");
            return new ErasedParameter(base.asClassOrInterfaceType().getNameAsString(), qualified, dimensions);
        }
        return new ErasedParameter(base.asString(), "", dimensions);
    }

    public boolean compatible(Parameter parameter) {
        ErasedParameter candidate = of(parameter.getType(), parameter.isVarArgs());
        return compatible(candidate);
    }

    public boolean compatible(MethodSignatures.ParameterType parameter) {
        ErasedParameter element = of(parameter.element(), false);
        return compatible(new ErasedParameter(element.name(), element.qualified(), parameter.dimensions()));
    }

    public boolean compatible(ErasedParameter candidate) {
        return dimensions == candidate.dimensions() && name.equals(candidate.name())
                && (qualified.isEmpty() || candidate.qualified().isEmpty() || qualified.equals(candidate.qualified()));
    }
}

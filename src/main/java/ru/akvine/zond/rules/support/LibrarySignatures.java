package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.MethodUsage;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.model.SymbolReference;
import com.github.javaparser.resolution.model.typesystem.ReferenceTypeImpl;
import com.github.javaparser.resolution.types.ResolvedArrayType;
import com.github.javaparser.resolution.types.ResolvedPrimitiveType;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import ru.akvine.zond.loaders.TypeImports;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Сопоставление методов из classpath с объявлениями проекта. Для JDK достаточно импортов файла. */
public final class LibrarySignatures {
    private final ReflectionTypeSolver platform = new ReflectionTypeSolver();

    public boolean platformReceiver(MethodCallExpr call, ProjectClasses classes) {
        Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
        if (scope == null || scope.isSuperExpr() || scope.isThisExpr()) {
            return false;
        }
        ClassOrInterfaceType type = LibraryTypes.declared(scope).flatMap(Type::toClassOrInterfaceType).orElse(null);
        if (type == null || classes.resolveType(type).isPresent() || ElementTypes.isTypeVariable(type)) {
            return false;
        }
        try {
            return platformType(type).isPresent();
        } catch (RuntimeException | LinkageError | StackOverflowError unavailable) {
            return false;
        }
    }

    public Optional<ResolvedReferenceType> resolve(ClassOrInterfaceType reference) {
        return Types.resolve(reference).filter(ResolvedType::isReferenceType).map(ResolvedType::asReferenceType)
                .or(() -> platformType(reference).map(type -> withArguments(type, reference)));
    }

    public ResolvedReferenceType withArguments(ResolvedReferenceType type, ClassOrInterfaceType reference) {
        if (reference.getTypeArguments().isEmpty() || type.getTypeDeclaration().isEmpty()) {
            return type;
        }
        List<ResolvedType> arguments = new ArrayList<>();
        for (Type argument : reference.getTypeArguments().get()) {
            Type element = argument.getElementType();
            ResolvedType resolved;
            if (element.isPrimitiveType()) {
                resolved = ResolvedPrimitiveType.byName(element.asString());
            } else if (element instanceof ClassOrInterfaceType named && !ElementTypes.isTypeVariable(named)) {
                resolved = platformType(named).orElse(null);
            } else {
                return type;
            }
            if (resolved == null) {
                return type;
            }
            for (int level = argument.getArrayLevel(); level > 0; level--) {
                resolved = new ResolvedArrayType(resolved);
            }
            arguments.add(resolved);
        }
        return new ReferenceTypeImpl(type.getTypeDeclaration().get(), arguments);
    }

    public static boolean compatible(MethodDeclaration candidate, MethodUsage signature,
                                     ResolvedReferenceType contract, TypeDeclaration<?> child) {
        if (candidate.getParameters().size() != signature.getNoParams()) {
            return false;
        }
        for (int i = 0; i < signature.getNoParams(); i++) {
            Parameter parameter = candidate.getParameter(i);
            MethodSignatures.ParameterType actualType = MethodSignatures.parameterType(parameter, child);
            int dimensions = actualType.dimensions();
            ResolvedType target = contract.typeParametersMap().replaceAll(signature.getParamType(i));
            while (target.isArray()) {
                target = target.asArrayType().getComponentType();
                dimensions--;
            }
            if (target.isTypeVariable()) {
                // На месте T может оказаться и массив, но не примитив без обёртки.
                if (dimensions < 0 || dimensions == 0 && actualType.element().isPrimitiveType()) {
                    return false;
                }
                continue;
            }
            if (dimensions != 0) {
                return false;
            }
            String name = target.isReferenceType() ? target.asReferenceType().getQualifiedName() : target.describe();
            String actual = LocalTypes.typeName(actualType.element());
            if (!name.equals(actual) && !name.endsWith("." + actual)) {
                return false;
            }
            if (actualType.element() instanceof ClassOrInterfaceType named
                    && MethodSignatures.qualifiedName(named).filter(value -> !value.equals(name)).isPresent()) {
                return false;
            }
        }
        return true;
    }

    public Optional<ResolvedReferenceType> platformType(ClassOrInterfaceType reference) {
        TypeImports imports = reference.findCompilationUnit().map(TypeImports::of).orElseThrow();
        String name = reference.getNameWithScope();
        String suffix = "." + name;
        Optional<String> explicit = imports.explicit().stream().filter(entry -> entry.endsWith(suffix)).findFirst();
        if (explicit.isPresent() || reference.getScope().isPresent()) {
            return platformType(explicit.orElse(name));
        }
        for (String prefix : imports.wildcards()) {
            Optional<ResolvedReferenceType> type = platformType(prefix + suffix);
            if (type.isPresent()) {
                return type;
            }
        }
        return platformType("java.lang" + suffix);
    }

    public Optional<ResolvedReferenceType> platformType(String name) {
        if (!name.startsWith("java.") && !name.startsWith("javax.")) {
            return Optional.empty();
        }
        SymbolReference<ResolvedReferenceTypeDeclaration> result = platform.tryToSolveType(name);
        return result.isSolved()
                ? Optional.of(new ReferenceTypeImpl(result.getCorrespondingDeclaration())) : Optional.empty();
    }
}

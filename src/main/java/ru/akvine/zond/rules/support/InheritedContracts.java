package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.AccessSpecifier;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.resolution.MethodUsage;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.model.SymbolReference;
import com.github.javaparser.resolution.model.typesystem.ReferenceTypeImpl;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import ru.akvine.zond.loaders.TypeImports;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/** Методы, унаследованные от класса, могут выполнять контракт интерфейса только у его потомков. */
public final class InheritedContracts {
    private final ProjectClasses classes;
    private final Set<MethodDeclaration> implementations = Collections.newSetFromMap(new IdentityHashMap<>());
    private final ReflectionTypeSolver platform = new ReflectionTypeSolver();

    private InheritedContracts(ProjectClasses classes) {
        this.classes = classes;
    }

    public static Set<MethodDeclaration> implementations(ProjectClasses classes, Set<TypeDeclaration<?>> reachable) {
        InheritedContracts contracts = new InheritedContracts(classes);
        for (TypeDeclaration<?> type : reachable) {
            if (type instanceof ClassOrInterfaceDeclaration child && !child.isInterface()
                    && !child.getImplementedTypes().isEmpty() && !child.getExtendedTypes().isEmpty()) {
                contracts.collect(child);
            }
        }
        return contracts.implementations;
    }

    private void collect(ClassOrInterfaceDeclaration child) {
        List<ClassOrInterfaceDeclaration> hierarchy = new ArrayList<>();
        Set<ClassOrInterfaceDeclaration> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        ClassOrInterfaceDeclaration current = child;
        while (current != null && visited.add(current)) {
            hierarchy.add(current);
            current = classes.parent(current).orElse(null);
        }
        if (hierarchy.size() < 2) {
            return;
        }
        Set<ClassOrInterfaceDeclaration> interfaces = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ClassOrInterfaceType reference : child.getImplementedTypes()) {
            collectInterface(reference, hierarchy, interfaces);
        }
    }

    private void collectInterface(ClassOrInterfaceType reference, List<ClassOrInterfaceDeclaration> hierarchy,
                                  Set<ClassOrInterfaceDeclaration> interfaces) {
        ClassOrInterfaceDeclaration contract = classes.resolve(reference).orElse(null);
        if (contract == null) {
            collectLibraryContract(reference, hierarchy);
            return;
        }
        if (!contract.isInterface() || !interfaces.add(contract)) {
            return;
        }
        for (MethodDeclaration declaration : contract.getMethods()) {
            select(hierarchy, declaration.getNameAsString(),
                    candidate -> MethodSignatures.overridesIn(candidate, declaration, hierarchy.getFirst()));
        }
        for (ClassOrInterfaceType parent : contract.getExtendedTypes()) {
            collectInterface(parent, hierarchy, interfaces);
        }
    }

    // Вызов через интерфейс выбирает ближайшую реализацию. Собственное override скрывает метод предка.
    private void select(List<ClassOrInterfaceDeclaration> hierarchy, String name, Predicate<MethodDeclaration> matches) {
        for (ClassOrInterfaceDeclaration owner : hierarchy) {
            List<MethodDeclaration> candidates = owner.getMethodsByName(name).stream()
                    .filter(method -> method.isPublic() && !method.isStatic())
                    .filter(matches).toList();
            if (!candidates.isEmpty()) {
                if (owner != hierarchy.getFirst() && candidates.size() == 1) {
                    implementations.add(candidates.getFirst());
                }
                return;
            }
        }
    }

    private void collectLibraryContract(ClassOrInterfaceType reference, List<ClassOrInterfaceDeclaration> hierarchy) {
        try {
            Optional<ResolvedReferenceType> resolved = Types.resolve(reference)
                    .filter(ResolvedType::isReferenceType).map(ResolvedType::asReferenceType)
                    .or(() -> platformType(reference));
            if (resolved.isEmpty()) {
                return;
            }
            collectMethods(resolved.get(), hierarchy);
            for (ResolvedReferenceType parent : resolved.get().getAllInterfacesAncestors()) {
                collectMethods(parent, hierarchy);
            }
        } catch (RuntimeException | LinkageError | StackOverflowError unavailable) {
            // Отсутствие транзитивной зависимости не даёт оснований скрывать одноимённые методы.
        }
    }

    private void collectMethods(ResolvedReferenceType contract, List<ClassOrInterfaceDeclaration> hierarchy) {
        for (MethodUsage signature : contract.getDeclaredMethods()) {
            if (!signature.getDeclaration().isStatic()
                    && signature.getDeclaration().accessSpecifier() == AccessSpecifier.PUBLIC) {
                select(hierarchy, signature.getName(),
                        candidate -> compatible(candidate, signature, contract, hierarchy.getFirst()));
            }
        }
    }

    private boolean compatible(MethodDeclaration candidate, MethodUsage signature, ResolvedReferenceType contract,
                               ClassOrInterfaceDeclaration child) {
        if (candidate.getParameters().size() != signature.getNoParams()) {
            return false;
        }
        for (int i = 0; i < signature.getNoParams(); i++) {
            Parameter parameter = candidate.getParameter(i);
            Type element = MethodSignatures.parameterElement(parameter, child);
            int dimensions = parameter.getType().getArrayLevel() + element.getArrayLevel()
                    + (parameter.isVarArgs() ? 1 : 0);
            ResolvedType target = contract.typeParametersMap().replaceAll(signature.getParamType(i));
            while (target.isArray()) {
                target = target.asArrayType().getComponentType();
                dimensions--;
            }
            if (dimensions != 0) {
                return false;
            }
            if (!target.isTypeVariable()) {
                String name = target.isReferenceType() ? target.asReferenceType().getQualifiedName() : target.describe();
                String actual = LocalTypes.typeName(element.getElementType());
                if (!name.equals(actual) && !name.endsWith("." + actual)) {
                    return false;
                }
            }
        }
        return true;
    }

    // Одиночные файлы и проекты без classpath всё равно могут явно импортировать интерфейсы JDK.
    private Optional<ResolvedReferenceType> platformType(ClassOrInterfaceType reference) {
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

    private Optional<ResolvedReferenceType> platformType(String name) {
        if (!name.startsWith("java.") && !name.startsWith("javax.")) {
            return Optional.empty();
        }
        SymbolReference<ResolvedReferenceTypeDeclaration> result = platform.tryToSolveType(name);
        return result.isSolved() && result.getCorrespondingDeclaration().isInterface()
                ? Optional.of(new ReferenceTypeImpl(result.getCorrespondingDeclaration())) : Optional.empty();
    }
}

package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import lombok.experimental.UtilityClass;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

@UtilityClass
public class SerializationTypes {
    private static final String SERIALIZABLE = "java.io.Serializable";
    private static final String EXTERNALIZABLE = "java.io.Externalizable";

    public boolean serializable(ClassOrInterfaceDeclaration type) {
        return type.getImplementedTypes().stream().anyMatch(SerializationTypes::marker)
                || type.getExtendedTypes().stream().anyMatch(SerializationTypes::marker);
    }

    public boolean marker(ClassOrInterfaceType type) {
        return supportsSerialization(type).orElseGet(() -> explicitMarker(type, SERIALIZABLE)
                || explicitMarker(type, EXTERNALIZABLE));
    }

    public boolean explicitMarker(ClassOrInterfaceType type, String qualifiedName) {
        if (type.getScope().isPresent()) {
            return qualifiedName.equals(type.getNameWithScope());
        }
        String simpleName = type.getNameAsString();
        return qualifiedName.endsWith("." + simpleName) && type.findCompilationUnit()
                .filter(unit -> unit.getImports().stream().noneMatch(entry ->
                        entry.getNameAsString().endsWith("." + simpleName)
                                && !qualifiedName.equals(entry.getNameAsString())))
                .filter(unit -> unit.getTypes().stream().noneMatch(local -> simpleName.equals(local.getNameAsString())))
                .isPresent();
    }

    // В отличие от проверки по короткому имени учитываются интерфейсы из jar. Если решатель
    // не нашёл хотя бы одного предка, не считаем отсутствие маркера доказанным.
    public Optional<Boolean> supportsSerialization(ClassOrInterfaceType type) {
        synchronized (Types.class) {
            try {
                return Types.resolve(type).filter(ResolvedType::isReferenceType)
                        .map(ResolvedType::asReferenceType)
                        .flatMap(ResolvedReferenceType::getTypeDeclaration)
                        .map(declaration -> hasMarker(declaration, new HashSet<>()));
            } catch (RuntimeException | StackOverflowError unresolved) {
                return Optional.empty();
            }
        }
    }

    public boolean hasMarker(ResolvedReferenceTypeDeclaration declaration, Set<String> visited) {
        String name = declaration.getQualifiedName();
        if (SERIALIZABLE.equals(name) || EXTERNALIZABLE.equals(name) || declaration.isEnum()) {
            return true;
        }
        if (!visited.add(name)) {
            return false;
        }
        for (ResolvedReferenceType parent : declaration.getAncestors(false)) {
            if (hasMarker(parent.getTypeDeclaration().orElseThrow(), visited)) {
                return true;
            }
        }
        return false;
    }
}

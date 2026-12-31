package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.AccessSpecifier;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.resolution.MethodUsage;
import com.github.javaparser.resolution.types.ResolvedReferenceType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Индекс открытых методов предков из JDK на время построения достижимости. */
public final class PlatformContracts {
    private final LibrarySignatures signatures = new LibrarySignatures();
    private final Map<ClassOrInterfaceType, Optional<Methods>> indexes = new IdentityHashMap<>();

    public record Contract(ResolvedReferenceType owner, MethodUsage method) {
    }

    public static final class Methods {
        private final Map<String, List<Contract>> named = new HashMap<>();

        public void add(ResolvedReferenceType type) {
            for (MethodUsage signature : type.getDeclaredMethods()) {
                AccessSpecifier access = signature.getDeclaration().accessSpecifier();
                if (signature.getDeclaration().isStatic()
                        || access != AccessSpecifier.PUBLIC && access != AccessSpecifier.PROTECTED) {
                    continue;
                }
                named.computeIfAbsent(signature.getName(), ignored -> new ArrayList<>())
                        .add(new Contract(type, signature));
            }
        }

        public boolean matches(MethodDeclaration method, TypeDeclaration<?> receiver) {
            for (Contract contract : named.getOrDefault(method.getNameAsString(), List.of())) {
                if (LibrarySignatures.compatible(method, contract.method(), contract.owner(), receiver)) {
                    return true;
                }
            }
            return false;
        }
    }

    public boolean mayOverride(ClassOrInterfaceType reference, TypeDeclaration<?> receiver, MethodDeclaration method) {
        if (!method.isPublic() && !method.isProtected()) {
            return false;
        }
        try {
            Optional<Methods> methods = indexes.computeIfAbsent(reference, this::index);
            return methods.isEmpty() || methods.get().matches(method, receiver);
        } catch (RuntimeException | LinkageError | StackOverflowError unavailable) {
            // Отсутствие сигнатуры в неполном classpath не доказывает, что реализация не нужна.
            return true;
        }
    }

    public Optional<Methods> index(ClassOrInterfaceType reference) {
        try {
            ResolvedReferenceType type = signatures.resolve(reference).orElse(null);
            if (type == null || !type.getQualifiedName().startsWith("java.")) {
                return Optional.empty();
            }
            Methods methods = new Methods();
            methods.add(type);
            for (ResolvedReferenceType parent : type.getAllAncestors()) {
                methods.add(parent);
            }
            return Optional.of(methods);
        } catch (RuntimeException | LinkageError | StackOverflowError unavailable) {
            return Optional.empty();
        }
    }
}

package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.PackageDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LibraryTypes;

import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Для кода разных модулей с одинаковыми именами пакетов действуют собственные package-info.java. */
public final class SourceNullness {
    private static final Set<String> NULLABLE = Set.of("Nullable", "CheckForNull");
    private static final Set<String> REQUIRED = Set.of("Nonnull", "NonNull", "NotNull");
    private final Set<CompilationUnit> marked = Collections.newSetFromMap(new IdentityHashMap<>());

    public SourceNullness(List<SourceFile> files) {
        Map<Path, String> packages = new HashMap<>();
        for (SourceFile file : files) {
            if (file.path().endsWith("package-info.java")) {
                file.unit().getPackageDeclaration().filter(pkg -> Boolean.TRUE.equals(defaults(pkg)))
                        .ifPresent(pkg -> packages.put(file.path().getParent(), pkg.getNameAsString()));
            }
        }
        if (!packages.isEmpty()) {
            for (SourceFile file : files) {
                String name = packages.get(file.path().getParent());
                if (name != null && file.unit().getPackageDeclaration().map(PackageDeclaration::getNameAsString)
                        .filter(name::equals).isPresent()) {
                    marked.add(file.unit());
                }
            }
        }
    }

    public boolean nullable(MethodDeclaration method) {
        return Annotations.hasAny(method, NULLABLE) || typeAnnotation(method, NULLABLE);
    }

    public boolean required(MethodDeclaration method) {
        if (nullable(method)) {
            return false;
        }
        if (method.getType().isPrimitiveType() || Annotations.hasAny(method, REQUIRED)
                || typeAnnotation(method, REQUIRED)) {
            return true;
        }
        if (!method.getType().isClassOrInterfaceType() || LibraryTypes.parameter(method,
                method.getType().asClassOrInterfaceType().getNameAsString()).isPresent()
                || Annotations.has(method, "NullnessUnspecified")
                || typeAnnotation(method, Set.of("NullnessUnspecified"))) {
            return false;
        }
        for (Node owner = method; owner != null; owner = owner.getParentNode().orElse(null)) {
            if (owner instanceof NodeWithAnnotations<?> annotated) {
                Boolean declared = defaults(annotated);
                if (declared != null) {
                    return declared;
                }
            }
            if (owner instanceof CompilationUnit unit) {
                return marked.contains(unit);
            }
        }
        return false;
    }

    private static boolean typeAnnotation(MethodDeclaration method, Set<String> names) {
        return method.getType().getAnnotations().stream()
                .anyMatch(annotation -> names.contains(annotation.getName().getIdentifier()));
    }

    private static Boolean defaults(NodeWithAnnotations<?> owner) {
        for (AnnotationExpr annotation : owner.getAnnotations()) {
            String name = annotation.getName().getIdentifier();
            if (!name.equals("NullMarked") && !name.equals("NullUnmarked")) {
                continue;
            }
            String fullName = "org.jspecify.annotations." + name;
            if (annotation.getNameAsString().equals(fullName)
                    || annotation.getNameAsString().equals(name) && LibraryTypes.imported(annotation, fullName, name)) {
                return name.equals("NullMarked");
            }
        }
        return null;
    }
}

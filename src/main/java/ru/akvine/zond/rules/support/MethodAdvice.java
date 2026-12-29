package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.loaders.TypeImports;

import java.util.Set;

/** Перехватчик оборачивает существующий вызов. Для признания точки входа нужна отдельная регистрация. */
public final class MethodAdvice {
    private static final String RESILIENCE = "org.springframework.resilience.annotation";
    private static final String SECURITY = "org.springframework.security.access";

    private MethodAdvice() {
    }

    public static boolean onlyAdvice(MethodDeclaration method) {
        return !method.getAnnotations().isEmpty() && method.getAnnotations().stream().allMatch(MethodAdvice::known);
    }

    public static boolean known(AnnotationExpr annotation) {
        String name = annotation.getName().getIdentifier();
        Set<String> namespaces = switch (name) {
            case "Transactional" -> Set.of("org.springframework.transaction.annotation", "jakarta.transaction", "javax.transaction");
            case "Cacheable", "CacheEvict", "CachePut", "Caching" -> Set.of("org.springframework.cache.annotation");
            case "Async" -> Set.of("org.springframework.scheduling.annotation");
            case "Retryable" -> Set.of("org.springframework.retry.annotation", RESILIENCE);
            case "ConcurrencyLimit" -> Set.of(RESILIENCE);
            case "PreAuthorize", "PostAuthorize", "PreFilter", "PostFilter" -> Set.of(SECURITY + ".prepost");
            case "Secured" -> Set.of(SECURITY + ".annotation");
            case "RolesAllowed" -> Set.of("jakarta.annotation.security", "javax.annotation.security");
            case "Validated" -> Set.of("org.springframework.validation.annotation");
            default -> Set.of();
        };
        if (namespaces.isEmpty() || ProjectDeclarations.of(annotation).annotation(annotation).isPresent()) {
            return false;
        }
        if (annotation.getName().getQualifier().isPresent()) {
            return namespaces.contains(annotation.getName().getQualifier().orElseThrow().asString());
        }
        TypeImports imports = annotation.findCompilationUnit().map(TypeImports::of).orElse(null);
        if (imports == null) {
            return false;
        }
        for (String type : imports.explicit()) {
            if (type.endsWith("." + name)) {
                return namespaces.contains(type.substring(0, type.length() - name.length() - 1));
            }
        }
        return namespaces.stream().anyMatch(imports.wildcards()::contains);
    }
}

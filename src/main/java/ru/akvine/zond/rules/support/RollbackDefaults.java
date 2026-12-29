package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.models.SourceFile;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Общая политика Spring для проверяемых исключений. Неопределённая конфигурация не скрывает находку. */
public final class RollbackDefaults {
    private static final String PACKAGE = "org.springframework.transaction.annotation";
    private final SpringConfigurations configurations;
    private final Map<Optional<Path>, Boolean> defaults = new HashMap<>();

    public RollbackDefaults(List<SourceFile> sources) {
        configurations = SpringConfigurations.of(sources);
    }

    public boolean allExceptions(SourceFile source) {
        return defaults.computeIfAbsent(configurations.application(source),
                ignored -> enabled(configurations.forSource(source)));
    }

    public static boolean enabled(List<SpringConfigurations.Registration> registrations) {
        boolean enabled = false;
        for (SpringConfigurations.Registration registration : registrations) {
            AnnotationExpr annotation = SpringConfigurations.annotation(
                    registration.type(), "EnableTransactionManagement", PACKAGE).orElse(null);
            if (annotation == null) {
                continue;
            }
            if (!allExceptions(annotation)) {
                return false;
            }
            enabled |= registration.certain();
        }
        return enabled;
    }

    public static boolean allExceptions(AnnotationExpr annotation) {
        Expression mode = Queries.member(annotation, "rollbackOn").map(Nodes::unwrap).orElse(null);
        if (mode == null) {
            return false;
        }
        if (mode.isNameExpr()) {
            return mode.asNameExpr().getNameAsString().equals("ALL_EXCEPTIONS");
        }
        if (!mode.isFieldAccessExpr() || !mode.asFieldAccessExpr().getNameAsString().equals("ALL_EXCEPTIONS")) {
            return false;
        }
        String owner = mode.asFieldAccessExpr().getScope().toString();
        return owner.equals("RollbackOn") || owner.equals(PACKAGE + ".RollbackOn");
    }
}

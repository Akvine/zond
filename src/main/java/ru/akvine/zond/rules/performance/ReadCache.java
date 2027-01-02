package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.ProxyAnnotations;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.TransactionScopes;

import java.util.Set;

/** Условный кэш может пропустить как поиск, так и сохранение результата. Самовызов не проходит через прокси. */
public record ReadCache(boolean disabled) {
    public static final ReadCache DEFAULT = new ReadCache(false);

    public enum Mode {
        NONE, CONDITIONAL, REUSABLE
    }

    public static ReadCache of(ScanContext context) {
        return new ReadCache(SpringConditions.of(context).setting("spring.cache.type")
                .map(String::trim).filter("none"::equalsIgnoreCase).isPresent());
    }

    public Mode mode(MethodCallExpr call, MethodDeclaration target) {
        if (target == null || !(target.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || !TransactionScopes.throughProxy(call, target)) {
            return Mode.NONE;
        }
        AnnotationExpr advice = ProxyAnnotations.advice(target, owner, Set.of("Cacheable"),
                ProjectDeclarations.of(target).ancestors(owner))
                .filter(annotation -> AnnotationOrigin.matches(annotation, "org.springframework.cache.annotation"))
                .orElse(null);
        if (advice == null || disabled && Evidence.member(advice, "cacheManager").isBlank()
                && Evidence.member(advice, "cacheResolver").isBlank()) {
            return Mode.NONE;
        }
        String condition = Evidence.member(advice, "condition").trim();
        String unless = Evidence.member(advice, "unless").trim();
        if (condition.equalsIgnoreCase("false") || unless.equalsIgnoreCase("true")) {
            return Mode.NONE;
        }
        if (!condition.isEmpty() && !condition.equalsIgnoreCase("true")
                || !unless.isEmpty() && !unless.equalsIgnoreCase("false")) {
            return Mode.CONDITIONAL;
        }
        return Mode.REUSABLE;
    }
}

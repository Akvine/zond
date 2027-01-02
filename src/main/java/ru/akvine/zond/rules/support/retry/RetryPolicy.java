package ru.akvine.zond.rules.support.retry;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LibraryAnnotations;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.SpringConditions;

import java.util.Set;
import java.util.concurrent.TimeUnit;

/** В Spring Retry maxAttempts включает исходный вызов. В Spring Framework 7 maxRetries считает только повторы. */
public record RetryPolicy(Family family, AnnotationExpr annotation, long attempts, long fixedDelayMillis) {
    public enum Family {
        NONE, SPRING_RETRY, SPRING_FRAMEWORK, RESILIENCE4J
    }

    private static final String RETRY = "org.springframework.retry.annotation";
    private static final String FRAMEWORK = "org.springframework.resilience.annotation";
    private static final String RESILIENCE = "io.github.resilience4j.retry.annotation";
    private static final Set<String> NAMES = Set.of("Retryable", "Retry");
    public static final RetryPolicy NONE = new RetryPolicy(Family.NONE, null, 1, -1);

    public static RetryPolicy of(MethodDeclaration method) {
        if (method.isPrivate() || method.isStatic() || method.isAbstract()) {
            return NONE;
        }
        AnnotationExpr annotation = Annotations.findEffective(method, NAMES).orElse(null);
        TypeDeclaration<?> owner = method.getParentNode().filter(TypeDeclaration.class::isInstance)
                .map(TypeDeclaration.class::cast).orElse(null);
        if (annotation == null && owner != null && !owner.getAnnotations().isEmpty()
                && !Annotations.has(method, "Recover")) {
            annotation = Annotations.findEffective(owner, NAMES).orElse(null);
        }
        if (annotation == null) {
            return NONE;
        }
        SpringConditions conditions = SpringConditions.forNode(method);
        if (conditions.match(method) == SpringConditions.Match.NO
                || owner != null && conditions.match(owner) == SpringConditions.Match.NO) {
            return NONE;
        }
        return parse(annotation);
    }

    public static RetryPolicy parse(AnnotationExpr annotation) {
        if (annotation.getName().getIdentifier().equals("Retry")) {
            if (!AnnotationOrigin.matches(annotation, RESILIENCE)
                    || !annotation.getNameAsString().equals(RESILIENCE + ".Retry")
                    && !LibraryTypes.imported(annotation, RESILIENCE + ".Retry", "Retry")) {
                return NONE;
            }
            return resilience(annotation);
        }
        boolean legacy = AnnotationOrigin.matches(annotation, RETRY);
        boolean modern = AnnotationOrigin.matches(annotation, FRAMEWORK);
        if (!legacy && !modern) {
            return NONE;
        }
        if (modern && (!legacy || LibraryTypes.imported(annotation, FRAMEWORK + ".Retryable", "Retryable")
                || Queries.member(annotation, "maxRetries").isPresent()
                || Queries.member(annotation, "maxRetriesString").isPresent())) {
            return framework(annotation);
        }
        return springRetry(annotation);
    }

    private static RetryPolicy springRetry(AnnotationExpr annotation) {
        String interceptor = RetryValues.member(annotation, "interceptor");
        if (interceptor == null || !interceptor.isEmpty()) {
            return new RetryPolicy(Family.SPRING_RETRY, annotation, -1, -1);
        }
        String count = RetryValues.first(annotation, "maxAttemptsExpression", "maxAttempts");
        long attempts = RetryValues.count(count, LibraryAnnotations.defaultNumber(annotation, "maxAttempts", 3));
        Expression policy = Queries.member(annotation, "backoff").orElse(null);
        long pause = policy == null ? 1000 : policy instanceof AnnotationExpr nested ? backoff(nested) : -1;
        return new RetryPolicy(Family.SPRING_RETRY, annotation, attempts, pause);
    }

    private static long backoff(AnnotationExpr backoff) {
        if (Queries.member(backoff, "multiplier").isPresent()
                || Queries.member(backoff, "multiplierExpression").isPresent()
                || Queries.member(backoff, "maxDelay").isPresent()
                || Queries.member(backoff, "maxDelayExpression").isPresent()) {
            return -1;
        }
        String amount = RetryValues.first(backoff, "delayExpression", "delay", "value");
        return RetryValues.count(amount, LibraryAnnotations.defaultNumber(backoff, "delay", 1000));
    }

    private static RetryPolicy framework(AnnotationExpr annotation) {
        long retries = RetryValues.count(RetryValues.first(annotation, "maxRetriesString", "maxRetries"),
                LibraryAnnotations.defaultNumber(annotation, "maxRetries", 3));
        long attempts = retries >= 0 && retries < Long.MAX_VALUE ? retries + 1 : -1;
        String jitter = RetryValues.first(annotation, "jitterString", "jitter");
        String multiplier = RetryValues.first(annotation, "multiplierString", "multiplier");
        long pause = RetryValues.count(jitter, 0) == 0 && "".equals(multiplier)
                ? frameworkDelay(annotation) : -1;
        return new RetryPolicy(Family.SPRING_FRAMEWORK, annotation, attempts, pause);
    }

    private static long frameworkDelay(AnnotationExpr annotation) {
        String value = RetryValues.first(annotation, "delayString", "delay");
        long delay = RetryValues.count(value, LibraryAnnotations.defaultNumber(annotation, "delay", 1000));
        if (delay < 0) {
            return RetryValues.millis(value, -1);
        }
        Expression unit = Queries.member(annotation, "timeUnit").orElse(null);
        if (unit == null) {
            return delay;
        }
        try {
            return TimeUnit.valueOf(LibrarySymbols.constantName(unit)).toMillis(delay);
        } catch (IllegalArgumentException unknown) {
            return -1;
        }
    }

    private static RetryPolicy resilience(AnnotationExpr annotation) {
        String name = RetryValues.member(annotation, "name");
        if (name == null || name.isBlank() || name.contains("#")) {
            return new RetryPolicy(Family.RESILIENCE4J, annotation, -1, -1);
        }
        SpringConditions conditions = SpringConditions.forNode(annotation);
        String prefix = "resilience4j.retry.instances." + name + ".";
        String base = conditions.setting(prefix + "base-config").orElse("default");
        String inherited = "resilience4j.retry.configs." + base + ".max-attempts";
        String key = conditions.hasSetting(prefix + "max-attempts") ? prefix + "max-attempts" : inherited;
        long count = conditions.hasSetting(key) ? RetryValues.count(conditions.setting(key).orElse(null), -1) : 3;
        return new RetryPolicy(Family.RESILIENCE4J, annotation, count, -1);
    }

    public boolean repeats() {
        return attempts > 1 && (annotation == null || annotation.isMarkerAnnotationExpr()
                || RetryFailures.of(this).canRepeat());
    }

    public long totalWaitMillis() {
        if (!repeats() || fixedDelayMillis <= 0) {
            return 0;
        }
        long intervals = attempts - 1;
        return fixedDelayMillis > Long.MAX_VALUE / intervals ? Long.MAX_VALUE : intervals * fixedDelayMillis;
    }
}

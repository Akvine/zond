package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Два разных @Retryable и два процессора @EnableResilientMethods требуют раздельной проверки. */
public enum SpringFeature {
    ASYNC("scheduling.annotation", "EnableAsync", "AsyncAnnotationBeanPostProcessor"),
    SCHEDULE("scheduling.annotation", "EnableScheduling", "ScheduledAnnotationBeanPostProcessor"),
    CACHE("cache.annotation", "EnableCaching", ""),
    SPRING_RETRY("retry.annotation", "EnableRetry", ""),
    RETRY("resilience.annotation", "EnableResilientMethods", "RetryAnnotationBeanPostProcessor"),
    LIMIT("resilience.annotation", "EnableResilientMethods", "ConcurrencyLimitBeanPostProcessor");

    private final String namespace;
    private final String enable;
    private final String processor;

    private SpringFeature(String namespace, String enable, String processor) {
        this.namespace = "org.springframework." + namespace;
        this.enable = enable;
        this.processor = processor.isEmpty() ? "" : this.namespace + "." + processor;
    }

    public String enable() {
        return enable;
    }

    public record Activation(boolean hasConfiguration, Set<SpringFeature> enabled) {
        public Activation {
            enabled = Set.copyOf(enabled);
        }
    }

    public static Activation activation(List<SpringConfigurations.Registration> registrations) {
        Set<SpringFeature> enabled = EnumSet.noneOf(SpringFeature.class);
        boolean configured = false;
        for (SpringConfigurations.Registration registration : registrations) {
            TypeDeclaration<?> type = registration.type();
            configured |= registration.configuration();
            for (SpringFeature feature : values()) {
                if (SpringConfigurations.annotation(type, feature.enable, feature.namespace).isPresent()) {
                    enabled.add(feature);
                }
            }
            for (MethodDeclaration method : type.getMethods()) {
                if (SpringConfigurations.annotation(method, "Bean", "org.springframework.context.annotation").isEmpty()
                        || SpringConditions.forNode(method).match(method) == SpringConditions.Match.NO) {
                    continue;
                }
                for (SpringFeature feature : values()) {
                    if (!feature.processor.isEmpty() && LibraryTypes.isType(method.getType(), feature.processor)) {
                        enabled.add(feature);
                    }
                }
            }
        }
        return new Activation(configured, enabled);
    }

    public static Optional<SpringFeature> required(NodeWithAnnotations<?> target, String name) {
        SpringFeature feature = switch (name) {
            case "Async" -> ASYNC;
            case "Scheduled", "Schedules" -> SCHEDULE;
            case "Cacheable", "CacheEvict", "CachePut", "Caching" -> CACHE;
            case "Retryable" -> SPRING_RETRY;
            case "ConcurrencyLimit" -> LIMIT;
            default -> null;
        };
        if (feature == null) {
            return Optional.empty();
        }
        AnnotationExpr annotation = Annotations.findEffective(target, Set.of(name)).orElse(null);
        if (annotation == null || ProjectDeclarations.of(annotation).annotation(annotation).isPresent()) {
            return Optional.empty();
        }
        if (feature == SPRING_RETRY && belongsTo(annotation, RETRY.namespace)) {
            feature = RETRY;
        }
        if (!AnnotationOrigin.matches(annotation, feature.namespace)) {
            return Optional.empty();
        }
        if (target instanceof TypeDeclaration<?> type && feature == CACHE && name.equals("Cacheable")
                && Annotations.has(type, "Entity") && !belongsTo(annotation, feature.namespace)) {
            return Optional.empty();
        }
        if (name.equals("Scheduled") && Queries.member(annotation, "cron").flatMap(ConstantValues::evaluate)
                .filter("-"::equals).isPresent()) {
            return Optional.empty();
        }
        return Optional.of(feature);
    }

    public static boolean belongsTo(AnnotationExpr annotation, String namespace) {
        String name = annotation.getName().getIdentifier();
        String full = namespace + "." + name;
        return annotation.getName().getQualifier().isPresent() ? annotation.getNameAsString().equals(full)
                : LibraryTypes.imported(annotation, full, name);
    }
}

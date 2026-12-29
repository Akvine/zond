package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.BuildFiles;
import ru.akvine.zond.rules.files.SpringVersions;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.SourceMarkers;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.SpringConfigurations;
import ru.akvine.zond.rules.support.SpringFeature;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Аннотация, которая ничего не делает, потому что то, что должно ее заметить, не подключено: нет {@code @Enable...}
 * либо стартер библиотеки рассчитан на другое поколение Spring Boot и его автонастройка не срабатывает
 */
@Component
public class MissingEnableAnnotationRule extends AbstractRule implements ProjectRule, ContextRule {
    // Аннотации resilience4j замечает аспект, который создает автонастройка стартера
    private static final Set<String> RESILIENCE_ANNOTATIONS = Set.of(
            "RateLimiter", "CircuitBreaker", "Retry", "Bulkhead", "TimeLimiter");
    private static final String RESILIENCE_PACKAGE = "io.github.resilience4j";
    private static final String RESILIENCE_GROUP = "io.github.resilience4j";
    private static final String RESILIENCE_STARTER = "resilience4j-spring-boot";
    private static final String BOOT2_STARTER = "resilience4j-spring-boot2";
    private static final String SPRING_CLOUD_STARTER = "spring-cloud-starter-circuitbreaker";
    private static final int JAKARTA_BOOT = 3;
    // Аспекты, собранные в проекте своими руками: аннотации работают и без автонастройки
    private static final SourceMarkers OWN_ASPECTS = new SourceMarkers(
            "RateLimiterAspect", "CircuitBreakerAspect", "RetryAspect", "BulkheadAspect", "TimeLimiterAspect",
            "resilience4j.springboot3", "ConfigurationOnMissingBean");

    @Override
    public String code() {
        return RuleCodes.MISSING_ENABLE_ANNOTATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует проект и ищет @Async, @Scheduled, @Cacheable, @Retryable, @ConcurrencyLimit без @Enable..."
                + " и аннотации resilience4j при стартере под другое поколение Spring Boot";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return checkProject(List.of(sourceFile));
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>(checkProject(context.sources()));
        violations.addAll(checkResilience(context));
        return violations;
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        SpringConfigurations configurations = SpringConfigurations.of(sourceFiles);
        Map<Optional<Path>, SpringFeature.Activation> activations = new HashMap<>();
        Map<Optional<Path>, Set<String>> reported = new HashMap<>();
        List<Violation> violations = new ArrayList<>();
        for (SourceFile source : sourceFiles) {
            if (ExecutionSources.test(source)) {
                continue;
            }
            Optional<Path> application = configurations.application(source);
            SpringFeature.Activation activation = activations.computeIfAbsent(application,
                    ignored -> SpringFeature.activation(configurations.forSource(source)));
            if (!activation.hasConfiguration()) {
                continue;
            }
            Set<String> missing = reported.computeIfAbsent(application, ignored -> new HashSet<>());
            for (TypeDeclaration<?> type : source.nodesOf(TypeDeclaration.class)) {
                if (!SpringConfigurations.available(type)) {
                    continue;
                }
                checkUsage(source, type, "типе", type.getNameAsString(), activation, missing, violations);
                for (MethodDeclaration method : type.getMethods()) {
                    if (method.getAnnotations().isEmpty() || Annotations.has(method, "Bean")
                            && SpringConditions.forNode(method).match(method) == SpringConditions.Match.NO) {
                        continue;
                    }
                    checkUsage(source, method, "методе", method.getNameAsString(), activation, missing, violations);
                }
            }
        }
        return violations;
    }

    public <T extends Node & NodeWithAnnotations<?>> void checkUsage(
            SourceFile source, T target, String kind, String targetName, SpringFeature.Activation activation,
            Set<String> reported, List<Violation> violations) {
        for (String name : Annotations.names(target).stream().sorted().toList()) {
            SpringFeature feature = SpringFeature.required(target, name).orElse(null);
            if (feature == null || activation.enabled().contains(feature) || !reported.add(feature.enable())) {
                continue;
            }
            violations.add(violation(source, target, "Для @" + name + " на " + kind + " '" + targetName
                    + "' в исходниках не найдено @" + feature.enable()
                    + ". Проверьте регистрацию обработчика в конфигурации Spring,"
                    + " включая XML и импортированные модули.").withConfidence(Confidence.PROBABLE));
        }
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    /**
     * {@code @RateLimiter} при resilience4j-spring-boot2 в приложении на Spring Boot 3: автонастройка второго
     * стартера записана в spring.factories, третья версия Boot ее оттуда не читает, и аспект не создается
     */
    private List<Violation> checkResilience(ScanContext context) {
        List<SpringVersions.Version> versions = SpringVersions.module(context).stream().map(SpringVersions.Declared::version).toList();
        if (versions.isEmpty() || versions.stream().anyMatch(version -> version.major() < JAKARTA_BOOT)) {
            return List.of();
        }
        Set<String> starters = new HashSet<>();
        for (TextFile file : context.textFiles()) {
            BuildFiles.dependencies(file, context).stream()
                    .filter(dependency -> !dependency.managed() && !dependency.isTestOnly())
                    .filter(dependency -> RESILIENCE_GROUP.equals(dependency.group())
                            && dependency.artifact().startsWith(RESILIENCE_STARTER)
                            || dependency.artifact().startsWith(SPRING_CLOUD_STARTER))
                    .forEach(dependency -> starters.add(dependency.artifact()));
        }
        if (!starters.equals(Set.of(BOOT2_STARTER))) {
            return List.of();
        }
        long annotated = 0;
        MethodDeclaration first = null;
        SourceFile firstSource = null;
        for (SourceFile sourceFile : context.sources()) {
            if (ExecutionSources.test(sourceFile) || sourceFile.unit().getImports().stream()
                    .noneMatch(declaration -> declaration.getNameAsString().startsWith(RESILIENCE_PACKAGE))) {
                continue;
            }
            for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
                if (method.getAnnotations().stream().map(this::nameOf).anyMatch(RESILIENCE_ANNOTATIONS::contains)) {
                    annotated++;
                    if (first == null) {
                        first = method;
                        firstSource = sourceFile;
                    }
                }
            }
        }
        if (first == null || context.sources().stream().filter(source -> !ExecutionSources.test(source))
                .anyMatch(OWN_ASPECTS::matches)) {
            return List.of();
        }
        String annotation = first.getAnnotations().stream()
                .map(this::nameOf)
                .filter(RESILIENCE_ANNOTATIONS::contains)
                .findFirst()
                .orElseThrow();
        // Об одной причине сообщаем один раз, на первом методе
        return List.of(violation(firstSource, first,
                "Для @" + annotation + " на методе '" + first.getNameAsString() + "' найден стартер "
                        + BOOT2_STARTER + " в проекте на Spring Boot " + versions.getFirst().major()
                        + ". Автонастройка аспекта может отсутствовать (таких методов в проекте: " + annotated
                        + "). Проверьте совместимость resilience4j-spring-boot3, AOP и регистрацию аспекта.")
                .withLevel(ErrorLevel.MAJOR).withConfidence(Confidence.PROBABLE));
    }

    public String nameOf(AnnotationExpr annotation) {
        return annotation.getName().getIdentifier();
    }
}

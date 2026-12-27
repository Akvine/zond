package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.loaders.TypeImports;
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
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.SourceMarkers;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Аннотация, которая ничего не делает, потому что то, что должно ее заметить, не подключено: нет {@code @Enable...}
 * либо стартер библиотеки рассчитан на другое поколение Spring Boot и его автонастройка не срабатывает
 */
@Component
public class MissingEnableAnnotationRule extends AbstractRule implements ProjectRule, ContextRule {
    // Аннотация на методе -> аннотация, без которой Spring ее не замечает
    private static final Map<String, String> REQUIRED = Map.of(
            "Async", "EnableAsync",
            "Scheduled", "EnableScheduling",
            "Cacheable", "EnableCaching",
            "CacheEvict", "EnableCaching",
            "CachePut", "EnableCaching",
            "Retryable", "EnableRetry");

    private static final Map<String, String> PROCESSORS = Map.of(
            "org.springframework.scheduling.annotation.AsyncAnnotationBeanPostProcessor", "EnableAsync",
            "org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor", "EnableScheduling");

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

    // Настройка приложения попала в проверку - значит, отсутствие @Enable... не случайность выборки файлов
    private static final Set<String> CONFIGURATION_ANNOTATIONS = Set.of("SpringBootApplication", "Configuration");

    @Override
    public String code() {
        return RuleCodes.MISSING_ENABLE_ANNOTATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует проект и ищет @Async, @Scheduled, @Cacheable, @Retryable без включающей их @Enable..."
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
        Set<String> typeAnnotations = new HashSet<>();
        for (SourceFile sourceFile : sourceFiles) {
            if (ExecutionSources.test(sourceFile)) {
                continue;
            }
            for (TypeDeclaration<?> type : sourceFile.nodesOf(TypeDeclaration.class)) {
                if (type.isAnnotationDeclaration() || Annotations.has(type, "TestConfiguration")) {
                    continue;
                }
                typeAnnotations.addAll(Annotations.names(type));
                for (MethodDeclaration method : type.getMethods()) {
                    if (Annotations.has(method, "Bean")) {
                        PROCESSORS.forEach((processor, enable) -> {
                            if (LibraryTypes.isType(method.getType(), processor)) {
                                typeAnnotations.add(enable);
                            }
                        });
                    }
                }
            }
        }

        List<Violation> violations = new ArrayList<>();
        if (typeAnnotations.stream().noneMatch(CONFIGURATION_ANNOTATIONS::contains)) {
            return violations;
        }

        // Об одной недостающей @Enable... сообщаем один раз, на первом методе
        Set<String> reported = new HashSet<>();
        for (SourceFile sourceFile : sourceFiles) {
            if (ExecutionSources.test(sourceFile)) {
                continue;
            }
            for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
                for (String name : Annotations.names(method).stream().sorted().toList()) {
                    String enable = REQUIRED.get(name);
                    if (enable == null || typeAnnotations.contains(enable) || reported.contains(enable)
                            || !springAnnotation(method, name)) {
                        continue;
                    }
                    reported.add(enable);
                    violations.add(violation(sourceFile, method,
                            "Для @" + name + " на методе '" + method.getNameAsString() + "' в исходниках не найдено @"
                                    + enable + ". Проверьте регистрацию обработчика в конфигурации Spring,"
                                    + " включая XML и импортированные модули.")
                            .withConfidence(Confidence.PROBABLE));
                }
            }
        }
        return violations;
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

    private boolean springAnnotation(MethodDeclaration method, String name) {
        AnnotationExpr annotation = Annotations.find(method, name)
                .or(() -> Annotations.findCarried(method, Set.of(name))).orElse(null);
        if (annotation == null || ProjectDeclarations.of(annotation).annotation(annotation).isPresent()) {
            return false;
        }
        String written = annotation.getNameAsString();
        if (written.contains(".")) {
            return written.startsWith("org.springframework.");
        }
        return annotation.findCompilationUnit().map(TypeImports::of).stream()
                .flatMap(imports -> imports.explicit().stream())
                .noneMatch(imported -> imported.endsWith("." + name) && !imported.startsWith("org.springframework."));
    }

    private String nameOf(AnnotationExpr annotation) {
        return annotation.getName().getIdentifier();
    }
}

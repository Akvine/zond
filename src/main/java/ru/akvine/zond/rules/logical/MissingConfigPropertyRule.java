package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.ScanRoots;
import ru.akvine.zond.rules.support.SpringPropertyCoverage;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValuePlaceholders;
import ru.akvine.zond.rules.support.binding.ExternalSettings;
import ru.akvine.zond.rules.support.binding.PropertyDefinitions;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class MissingConfigPropertyRule extends AbstractContextRule {
    private static final Pattern CONDITIONAL = Pattern.compile("Profile|Conditional\\w*");
    // java.io.tmpdir, user.home, os.name: системные свойства JVM задает сама
    private static final Set<String> SYSTEM_PROPERTY_PREFIXES = Set.of("java.", "user.", "os.", "file.", "sun.");
    private static final Set<String> SYSTEM_PROPERTIES = Set.of("line.separator", "path.separator");

    @Override
    public String code() {
        return RuleCodes.MISSING_CONFIG_PROPERTY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и настройки и ищет @Value с ключом, которого нет ни в одном файле настроек";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        // Настройки в проверку не попали - судить о том, чего в них нет, нельзя
        if (context.configFiles().isEmpty()) {
            return violations;
        }
        // Бин из пакета, который не сканирует ни одно приложение проекта (клиент для другого продукта),
        // здесь не создается, и его свойства в настройках этого приложения не нужны
        PropertyDefinitions properties = PropertyDefinitions.of(context);
        ProjectClasses classes = ProjectClasses.of(context.sources());
        ScanRoots roots = ScanRoots.of(context.sources());
        for (SourceFile sourceFile : context.sources()) {
            for (AnnotationExpr annotation : sourceFile.nodesOf(AnnotationExpr.class)) {
                if (!ValuePlaceholders.isValue(annotation) || TestClasses.isInside(annotation)
                        || annotation.findAncestor(ClassOrInterfaceDeclaration.class).filter(type -> !roots.isCreated(type)).isPresent()) {
                    continue;
                }
                String text = ValuePlaceholders.textOf(annotation, classes);
                List<ValuePlaceholders.Required> requests = ValuePlaceholders.required(text,
                        key -> supplied(key, sourceFile, annotation, properties, context));
                Set<String> missing = new HashSet<>();
                for (ValuePlaceholders.Required request : requests) {
                    String key = request.key();
                    if (ValuePlaceholders.isEnvironmentVariable(key) || !missing.add(key)
                            || supplied(key, sourceFile, annotation, properties, context)) {
                        continue;
                    }
                    String fallback = request.nested()
                            ? " Подстановка требуется, если нет значения для '" + request.fallbackFor() + "'." : "";
                    Violation violation = violation(sourceFile, annotation, "Свойства '" + key
                            + "' нет в доступных модулю файлах настроек." + fallback
                            + " Если значение не передано извне, Spring не сможет выполнить подстановку в @Value."
                            + " Проверьте имя ключа или задайте значение по умолчанию ${" + key + ":...}.");
                    violations.add(request.nested() || isConditional(annotation)
                            ? violation.withConfidence(Confidence.SUSPICION) : violation);
                }
            }
        }
        return violations;
    }

    public boolean supplied(String key, SourceFile source, AnnotationExpr annotation,
                            PropertyDefinitions properties, ScanContext context) {
        return !properties.files(key, source.path()).isEmpty() || isSystemProperty(key)
                || SpringPropertyCoverage.guaranteed(annotation, key, Set.of())
                || ExternalSettings.supplied(key, context);
    }

    // Бин под @Profile либо @ConditionalOn...: нужен не при каждом запуске
    private boolean isConditional(AnnotationExpr value) {
        return value.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(type -> type.getAnnotations().stream()
                        .anyMatch(annotation -> CONDITIONAL.matcher(annotation.getName().getIdentifier()).matches()))
                .isPresent();
    }

    private boolean isSystemProperty(String key) {
        return SYSTEM_PROPERTIES.contains(key) || SYSTEM_PROPERTY_PREFIXES.stream().anyMatch(key::startsWith);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}

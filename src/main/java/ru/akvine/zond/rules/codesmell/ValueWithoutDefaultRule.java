package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.expr.AnnotationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.files.GitIgnore;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.SpringPropertyCoverage;
import ru.akvine.zond.rules.support.binding.PropertyDefinitions;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.TestProfileCoverage;
import ru.akvine.zond.rules.support.ValuePlaceholders;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class ValueWithoutDefaultRule extends AbstractContextRule {
    private static final String FROM_TESTS = " из тестов";

    /**
     * Чем грозит отсутствие значения по умолчанию
     *
     * @param untracked свойство задано только в файле, закрытом .gitignore: в хранилище его значения нет
     */
    public record Problem(String text, boolean untracked) {
    }

    @Override
    public String code() {
        return RuleCodes.VALUE_WITHOUT_DEFAULT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сверяет код с настройками и ищет @Value без значения по умолчанию, для которого свойство"
                + " не задано в основном файле настроек";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        GitIgnore ignore = GitIgnore.of(context.root());
        TestProfileCoverage tests = new TestProfileCoverage(context.sources());
        ProjectClasses classes = ProjectClasses.of(context.sources());
        PropertyDefinitions properties = PropertyDefinitions.of(context);
        for (SourceFile sourceFile : context.sources()) {
            for (AnnotationExpr annotation : sourceFile.nodesOf(AnnotationExpr.class)) {
                if (!ValuePlaceholders.isValue(annotation)) {
                    continue;
                }
                boolean inTest = ExecutionSources.test(sourceFile) || TestClasses.isInside(annotation);
                String text = ValuePlaceholders.textOf(annotation, classes);
                List<ValuePlaceholders.Required> requests = ValuePlaceholders.required(text, key ->
                        !properties.files(key, sourceFile.path()).isEmpty()
                                || SpringPropertyCoverage.guaranteed(annotation, key, Set.of()));
                for (ValuePlaceholders.Required request : requests) {
                    Problem problem = describe(annotation, request.key(), properties, sourceFile.path(), inTest, ignore, tests)
                            .orElse(null);
                    if (problem == null) {
                        continue;
                    }
                    // Фрагменты вокруг подстановки и соседние значения по умолчанию могут содержать секреты.
                    String expression = "${" + request.key() + "}";
                    String label = expression.equals(text) ? "@Value(\"" + expression + "\")"
                            : "Подстановка " + expression + " в @Value";
                    Violation violation = violation(sourceFile, annotation, label + " без значения по умолчанию"
                            + problem.text());
                    violations.add(problem.untracked() ? violation.withLevel(ErrorLevel.MINOR) : violation);
                    break;
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    /**
     * @return чем грозит отсутствие значения по умолчанию; пусто, если свойство задано в основном файле настроек
     * и потому есть в любом окружении
     */
    public Optional<Problem> describe(AnnotationExpr annotation, String key, List<ConfigFile> configFiles,
                                      boolean inTest, GitIgnore ignore) {
        PropertyDefinitions properties = new PropertyDefinitions(configFiles, Modules.of(List.of()));
        return describe(annotation, key, properties, Modules.fileOf(annotation).orElse(null), inTest, ignore,
                new TestProfileCoverage(List.of()));
    }

    public Optional<Problem> describe(AnnotationExpr annotation, String key, PropertyDefinitions properties,
                                      Path reader, boolean inTest, GitIgnore ignore, TestProfileCoverage tests) {
        // Настройки в проверку не попали: задано свойство или нет, неизвестно
        if (properties.isEmpty()) {
            if (SpringPropertyCoverage.guaranteed(annotation, key, Set.of())) {
                return Optional.empty();
            }
            return Optional.of(new Problem(". Файлы настроек не проверялись. При создании бина возможна ошибка,"
                    + " если свойства нет в окружении и других внешних источниках. Для необязательного свойства"
                    + " задайте значение по умолчанию ${ключ:значение}.", false));
        }
        List<ConfigFile> defining = properties.files(key, reader);
        // Тестовый профиль не меняет ни доступность основного профиля, ни статус .gitignore.
        // Когда значение найдено только в тестах, оставляем его как причину отсутствия при развёртывании.
        if (!inTest && defining.stream().anyMatch(file -> !TestPaths.isTest(file.path()))) {
            defining = defining.stream().filter(file -> !TestPaths.isTest(file.path())).toList();
        }
        // Основной файл читается при любом профиле; настройки тестов коду приложения не достаются
        boolean inMainFile = defining.stream()
                .anyMatch(file -> ConfigKeys.profile(file.path()).isEmpty() && (inTest || !file.isNonProduction()));
        if (inMainFile) {
            return Optional.empty();
        }
        Set<String> activeProfiles = defining.stream()
                .filter(file -> inTest || !TestPaths.isTest(file.path()))
                .filter(file -> !ignore.isIgnored(file.path()))
                .filter(file -> file.profileLines().isEmpty() && file.find("spring.config.activate.on-profile").isEmpty())
                .map(file -> ConfigKeys.profile(file.path()))
                .filter(profile -> !profile.isEmpty())
                .collect(Collectors.toSet());
        if (SpringPropertyCoverage.guaranteed(annotation, key, activeProfiles)
                || inTest && tests.covers(annotation, activeProfiles)) {
            return Optional.empty();
        }
        if (defining.isEmpty()) {
            // О свойстве, которого нет ни в одном файле, сообщает MissingConfigPropertyRule. Переменную окружения
            // в файлах и не задают - о ней говорим здесь
            return ValuePlaceholders.isEnvironmentVariable(key)
                    ? Optional.of(new Problem(". '" + key + "' - переменная окружения. Если при создании бина"
                    + " ни окружение, ни другие источники не предоставят значение, Spring может отклонить"
                    + " подстановку. Проверьте конфигурацию развертывания.", false))
                    : Optional.empty();
        }
        // Файлы профилей, которые есть в хранилище: application-prod.yml. Файл, закрытый .gitignore, есть только
        // на машине разработчика
        List<ConfigFile> profiles = defining.stream()
                .filter(file -> !ConfigKeys.profile(file.path()).isEmpty())
                .toList();
        List<ConfigFile> untracked = profiles.stream().filter(file -> ignore.isIgnored(file.path())).toList();
        if (!untracked.isEmpty() && untracked.size() == profiles.size()) {
            String hidden = untracked.stream()
                    .map(file -> file.path().getFileName().toString())
                    .distinct()
                    .sorted()
                    .collect(Collectors.joining(", "));
            return Optional.of(new Problem(". В проверенных файлах свойство '" + key + "' задано только в "
                    + hidden + ". Эти настройки подпадают под .gitignore. На чистой копии проекта создание бина"
                    + " может завершиться ошибкой, если значение отсутствует и во внешних источниках."
                    + " Проверьте способ передачи свойства при развертывании.", true));
        }
        String places = defining.stream()
                .map(file -> file.path().getFileName() + (ConfigKeys.profile(file.path()).isEmpty() ? FROM_TESTS : ""))
                .distinct()
                .sorted()
                .collect(Collectors.joining(", "));
        return Optional.of(new Problem(". В проверенных файлах свойство '" + key + "' задано только в " + places
                + ". Если бин создаётся без этих настроек и внешние источники не предоставляют значение,"
                + " возможна ошибка подстановки. Проверьте активные профили и источники конфигурации.", false));
    }
}

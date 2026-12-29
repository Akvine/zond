package ru.akvine.zond.rules.codesmell;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.PropertyReaders;
import ru.akvine.zond.rules.support.SpringBinding;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Component
public class UnusedConfigPropertyRule extends AbstractContextRule {
    private static final String TEST_DIRECTORY = "test";

    /**
     * Место, где свойство задано
     */
    public record Place(ConfigFile file, ConfigProperty property) {
    }

    public record Setting(Optional<Path> application, String name) {
    }

    @Override
    public String code() {
        return RuleCodes.UNUSED_CONFIG_PROPERTY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет неиспользуемые настройки и проверяет ключи и типы значений @ConfigurationProperties";
    }

    // Свойство может читать библиотека или код, который собирает ключ из частей: этого по проекту не видно
    @Override
    public Confidence confidence() {
        return Confidence.PROBABLE;
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        // Кода в проверке нет - сказать, что свойство никто не читает, нельзя
        if (context.sources().isEmpty() || context.configFiles().isEmpty()) {
            return violations;
        }

        PropertyReaders readers = new PropertyReaders(context);
        Modules modules = Modules.of(context.sources());
        SpringBinding binding = new SpringBinding(context.sources());
        Set<Setting> unknownKeys = new HashSet<>();
        Map<Setting, List<Place>> unused = new LinkedHashMap<>();
        // Разделы настроек (первое слово ключа), из которых код читает хотя бы одно свойство
        Set<Setting> ownSections = new HashSet<>();
        boolean testsExcluded = ExecutionSources.testsExcluded(context.sources().getFirst());
        for (ConfigFile configFile : context.configFiles()) {
            Optional<Path> module = modules.moduleOf(configFile.path());
            Optional<Path> application = modules.applicationOf(configFile.path());
            boolean missingReaders = testsExcluded && (isTestFile(configFile.path())
                    || TEST_DIRECTORY.equalsIgnoreCase(ConfigKeys.profile(configFile.path())));
            for (ConfigProperty property : configFile.properties()) {
                String key = ConfigKeys.normalize(property.key());
                Optional<SpringBinding.Selection> match = binding.selection(key, module);
                SpringBinding.Problem problem = match.flatMap(selection ->
                        binding.checkBindings(property, selection, module)).orElse(null);
                if (problem != null && !problem.unknownKey()) {
                    violations.add(violation(configFile.path(), property.line(), problem.message())
                            .withLevel(ErrorLevel.MAJOR));
                    continue;
                }
                // application-test.* часто лежит в main/resources. При исключённых тестах
                // проверяем тип значения, но не судим об отсутствии потребителей профиля.
                if (missingReaders) {
                    continue;
                }
                boolean read = readers.reads(property.key(), configFile.path());
                if (problem != null && !read) {
                    if (unknownKeys.add(new Setting(application, key))) {
                        violations.add(violation(configFile.path(), property.line(), problem.message()));
                    }
                    continue;
                }
                if (ConfigKeys.isFramework(property.key())) {
                    continue;
                }
                if (read || match.isPresent()) {
                    ownSections.add(new Setting(application, sectionOf(key)));
                } else {
                    unused.computeIfAbsent(new Setting(application, key), name -> new ArrayList<>())
                            .add(new Place(configFile, property));
                }
            }
        }
        for (List<Place> places : unused.values()) {
            // Показываем в основном файле приложения, если свойство там есть: настройки тестов - в последнюю очередь
            Place shown = places.stream()
                    .min(Comparator.comparing((Place place) -> isTestFile(place.file().path()))
                            .thenComparing(place -> !ConfigKeys.profile(place.file().path()).isEmpty()))
                    .orElseThrow();
            boolean testProperty = isTestFile(shown.file().path());
            long others = places.stream().map(place -> place.file().path())
                    .filter(path -> isTestFile(path) == testProperty).distinct().count() - 1;
            // Из этого раздела код не читает ничего: скорее всего, весь раздел принадлежит библиотеке
            Setting section = new Setting(modules.applicationOf(shown.file().path()),
                    sectionOf(ConfigKeys.normalize(shown.property().key())));
            boolean foreignSection = !ownSections.contains(section);
            Violation violation = violation(shown.file().path(), shown.property().line(),
                    "Для свойства '" + shown.property().key() + "' не найдено чтение в доступном коде и метаданных"
                            + (others > 0 ? " (задано еще в " + others + " файл(ах) настроек)" : "")
                            + ". Проверьте имя и возможное чтение библиотекой или по динамическому ключу.");
            violations.add(foreignSection ? violation.withConfidence(Confidence.SUSPICION) : violation);
        }
        return violations;
    }

    // Свойство из общего файла настроек лишнее, только если его не читает ни одна часть проекта
    @Override
    public boolean judgesByAbsenceInCode() {
        return true;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    // app.mail.host -> app
    public String sectionOf(String key) {
        int dot = key.indexOf('.');
        return dot < 0 ? key : key.substring(0, dot);
    }

    public boolean isTestFile(Path path) {
        return TestPaths.isTest(path);
    }
}

package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.ConfigKeys;
import ru.akvine.zond.rules.files.ConfigSections;
import ru.akvine.zond.rules.files.ConfigSections.Section;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

@Component
public class ProfilePropertyMissingRule extends AbstractContextRule {
    private static final RuleParameter COMPARE_FILES = new RuleParameter("compare-files", 0,
            "1 включает сверку ключей одноимённых файлов .properties, .yml и .yaml в одном каталоге");
    private static final RuleParameter INCLUDE_FRAMEWORK = new RuleParameter("include-framework", 0,
            "1 включает стандартные настройки Spring и библиотек при сравнении разных профилей");
    private static final RuleParameter SHOWN_KEYS = new RuleParameter("max-shown-keys", 5,
            "Сколько пропущенных ключей показывать в сообщении. При 0 выводятся все ключи");

    @Override
    public List<RuleParameter> parameters() {
        return List.of(COMPARE_FILES, INCLUDE_FRAMEWORK, SHOWN_KEYS);
    }

    @Override
    public String code() {
        return RuleCodes.PROFILE_PROPERTY_MISSING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет пропущенные ключи в профилях Spring и по настройке сравнивает файлы одного профиля";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        ConfigSections sections = ConfigSections.of(context);
        List<Violation> violations = new ArrayList<>();
        if (value(COMPARE_FILES) > 0) {
            for (List<Section> group : sections.matchingFiles()) {
                compareFiles(group, violations);
            }
        }
        Map<Path, List<ConfigFile>> groups = new LinkedHashMap<>();
        for (ConfigFile file : context.configFiles()) {
            Path group = file.path().toAbsolutePath().normalize().resolveSibling(ConfigKeys.baseName(file.path()));
            groups.computeIfAbsent(group, key -> new ArrayList<>()).add(file);
        }
        ProfileReaders readers = null;
        for (List<ConfigFile> group : groups.values()) {
            long profiles = group.stream().flatMap(file -> sections.sections(file).stream())
                    .map(Section::profile).filter(name -> !name.isEmpty()).distinct().limit(2).count();
            if (profiles < 2) {
                continue;
            }
            if (readers == null) {
                readers = new ProfileReaders(context);
            }
            ProfileKeys keys = new ProfileKeys(readers, value(INCLUDE_FRAMEWORK) > 0);
            for (ConfigFile file : group) {
                if (!readers.separateResource(file, group)) {
                    sections.sections(file).forEach(keys::add);
                }
            }
            for (ProfileKeys.Missing missing : keys.missing()) {
                Section target = missing.target();
                String message = "В профиле '" + target.profile() + "' пропущены свойства из других профилей ("
                        + missing.keys().size() + "). Проверьте " + names(missing.keys())
                        + ". Обязательные свойства могут поступать из внешних источников.";
                violations.add(violation(target.file().path(), target.line(), message).withConfidence(Confidence.SUSPICION));
            }
        }
        return violations;
    }

    private void compareFiles(List<Section> group, List<Violation> violations) {
        Map<String, ConfigProperty> all = new LinkedHashMap<>();
        for (Section section : group) {
            section.keys().forEach(all::putIfAbsent);
        }
        String counts = group.stream().map(section ->
                        section.file().path().getFileName() + " (" + section.keys().size() + ")")
                .sorted().collect(Collectors.joining(", "));
        for (Section section : group) {
            if (section.keys().size() == all.size()) {
                continue;
            }
            Set<String> missing = new TreeSet<>();
            all.forEach((key, property) -> {
                if (!section.keys().containsKey(key)) {
                    missing.add(property.key());
                }
            });
            String profile = section.profile().isEmpty() ? "" : " для профиля '" + section.profile() + "'";
            String message = "Различаются наборы ключей" + profile + " в " + counts + ". В файле "
                    + section.file().path().getFileName() + (missing.size() == 1 ? " отсутствует ключ " : " отсутствуют ключи ") + names(missing)
                    + ". Всего пропущено " + missing.size() + ". Проверьте, должны ли файлы совпадать.";
            violations.add(violation(section.file().path(), section.line(), message).withConfidence(Confidence.SUSPICION));
        }
    }

    private String names(Set<String> keys) {
        int maximum = value(SHOWN_KEYS);
        if (maximum == 0 || keys.size() <= maximum) {
            return String.join(", ", keys);
        }
        return keys.stream().limit(maximum).collect(Collectors.joining(", ")) + " и другие";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}

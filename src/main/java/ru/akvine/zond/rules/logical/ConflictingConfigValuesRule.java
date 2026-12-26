package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.ConfigSections;
import ru.akvine.zond.rules.files.ConfigSections.Section;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class ConflictingConfigValuesRule extends AbstractContextRule {
    @Override
    public String code() {
        return RuleCodes.CONFLICTING_CONFIG_VALUES_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует настройки и ищет свойства, заданные по-разному в .properties и .yml одного профиля";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (List<Section> group : ConfigSections.of(context).matchingFiles()) {
            Optional<Section> winner = group.stream().filter(Section::properties).findFirst();
            if (winner.isEmpty()) {
                continue;
            }
            for (Section yaml : group) {
                if (!yaml.properties()) {
                    compare(yaml, winner.get(), violations);
                }
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    private void compare(Section yaml, Section properties, List<Violation> violations) {
        for (Map.Entry<String, ConfigProperty> entry : yaml.keys().entrySet()) {
            ConfigProperty winner = properties.keys().get(entry.getKey());
            ConfigProperty value = entry.getValue();
            if (winner != null && !winner.value().equals(value.value())) {
                String profile = yaml.profile().isEmpty() ? "" : " в профиле '" + yaml.profile() + "'";
                violations.add(violation(yaml.file().path(), value.line(),
                        "Свойство '" + value.key() + "'" + profile + " перекрыто другим значением из '"
                                + properties.file().path().getFileName() + "' в строке " + winner.line()
                                + ". Проверьте, где его следует задать."));
            }
        }
    }
}

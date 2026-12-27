package ru.akvine.zond.rules.logical;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.ValuePlaceholders;
import ru.akvine.zond.rules.support.binding.ExternalSettings;
import ru.akvine.zond.rules.support.binding.MicroProfileBindings;

@Component
public class MissingMicroProfileConfigRule extends EnterpriseRule {
    public MissingMicroProfileConfigRule() {
        super(RuleCodes.MISSING_MICRO_PROFILE_CONFIG_RULE_CODE,
                "Не найдено обязательное свойство MicroProfile Config или SmallRye",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ScanContext context = scan.context();
        if (context.configFiles().isEmpty()) {
            return;
        }
        List<MicroProfileBindings.Usage> usages = MicroProfileBindings.of(context).usages();
        if (usages.isEmpty()) {
            return;
        }
        Modules modules = Modules.of(context.sources());
        Map<Optional<Path>, Set<String>> keys = new HashMap<>();
        for (MicroProfileBindings.Usage usage : usages) {
            if (!usage.required() || usage.key().contains("${") || ValuePlaceholders.isEnvironmentVariable(usage.key())) {
                continue;
            }
            Optional<Path> file = Modules.fileOf(usage.source());
            Optional<Path> module = file.flatMap(modules::moduleOf);
            Set<String> visible = keys.computeIfAbsent(module, ignored -> keys(context, file, modules));
            if (visible.contains(usage.key()) || usage.prefix() && visible.stream()
                    .anyMatch(key -> key.startsWith(usage.key() + "[") || key.startsWith(usage.key() + "."))) {
                continue;
            }
            if (!ExternalSettings.supplied(usage.key(), context)) {
                scan.report(usage.source(), "Для '" + usage.key()
                        + "' нет локального значения и значения по умолчанию. Проверьте внешние ConfigSource"
                        + " и переменные окружения");
            }
        }
    }

    private Set<String> keys(ScanContext context, Optional<Path> source, Modules modules) {
        Set<String> result = new HashSet<>();
        for (ConfigFile file : context.configFiles()) {
            if (TestPaths.isTest(file.path()) || source.isPresent() && modules.areSeparate(source.get(), file.path())) {
                continue;
            }
            for (ConfigProperty property : file.properties()) {
                String name = property.key();
                if (name.startsWith("%") && name.contains(".")) {
                    name = name.substring(name.indexOf('.') + 1);
                }
                result.add(name);
            }
        }
        return result;
    }
}

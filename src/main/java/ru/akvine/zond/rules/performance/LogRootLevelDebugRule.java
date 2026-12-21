package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.LogConfigs;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Component
public class LogRootLevelDebugRule extends AbstractContextRule {
    private static final String ROOT = "root";
    private static final String LEVEL = "level";
    private static final String SPRING_PROFILE = "springProfile";
    private static final String NAME = "name";
    private static final Set<String> VERBOSE_LEVELS = Set.of("debug", "trace", "all");

    @Override
    public String code() {
        return RuleCodes.LOG_ROOT_LEVEL_DEBUG_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует logback.xml и log4j2.xml и ищет корневой логгер с уровнем DEBUG или TRACE";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (TextFile file : context.textFiles()) {
            LogConfigs.production(file).filter(root -> !localOnly(file, context))
                    .ifPresent(root -> check(file, root, violations));
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    private boolean localOnly(TextFile file, ScanContext context) {
        String name = file.name().toLowerCase(Locale.ROOT);
        if (Set.of("logback.xml", "logback-spring.xml", "log4j2.xml", "log4j2-spring.xml").contains(name)) {
            return false;
        }
        boolean found = false;
        for (ConfigFile config : context.configFiles()) {
            for (ConfigProperty property : config.properties()) {
                if (!property.key().equals("logging.config")) {
                    continue;
                }
                String value = property.value().replace("classpath:", "").replace("file:", "");
                if (value.equals(file.name()) || value.endsWith("/" + file.name())) {
                    if (!config.isNonProduction(property)) {
                        return false;
                    }
                    found = true;
                }
            }
        }
        return found;
    }

    private void check(TextFile file, XmlElement element, List<Violation> violations) {
        for (XmlElement child : element.children()) {
            if (child.name().equals(SPRING_PROFILE) && ConfigFile.isNonProductionProfile(child.attribute(NAME))) {
                continue;
            }
            String level = child.attribute(LEVEL).toLowerCase(Locale.ROOT);
            if (child.name().equalsIgnoreCase(ROOT) && VERBOSE_LEVELS.contains(level)) {
                violations.add(violation(file.path(), child.line(),
                        "Корневой логгер с уровнем " + level.toUpperCase(Locale.ROOT) + " может увеличить объём журнала"
                                + " и время записи. При необходимости ограничьте подробное логирование отдельными пакетами."));
            }
            check(file, child, violations);
        }
    }
}

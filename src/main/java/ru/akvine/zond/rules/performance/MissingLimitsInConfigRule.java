package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractConfigRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.RuleCodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Component
public class MissingLimitsInConfigRule extends AbstractConfigRule implements ContextRule {
    private static final String DATASOURCE_URL = "spring.datasource.url";
    private static final String POOL_TYPE = "spring.datasource.type";
    private static final String MULTIPART_ENABLED = "spring.servlet.multipart.enabled";
    private static final String POOL_SIZE = "spring.datasource.hikari.maximum-pool-size";
    private static final String MULTIPART_PREFIX = "spring.servlet.multipart.";
    private static final String MAX_FILE_SIZE = "spring.servlet.multipart.max-file-size";

    @Override
    public String code() {
        return RuleCodes.MISSING_LIMITS_IN_CONFIG_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует файлы настроек и ищет незаданные пределы: размер пула соединений и загружаемого файла";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return List.of();
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        Optional<ConfigFile> packaged = SpringConfigOrigins.packagedFile(context);
        List<Violation> findings = new ArrayList<>();
        for (ConfigFile file : context.configFiles()) {
            Optional<ConfigFile> inherited = packaged.filter(base -> file != base)
                    .filter(base -> inheritsBase(file, base)
                            || SpringConfigOrigins.isAdditionalFile(file.path(), context));
            findings.addAll(checkFile(file, inherited));
        }
        return findings;
    }

    @Override
    public List<Violation> checkConfig(ConfigFile configFile) {
        return checkFile(configFile, Optional.empty());
    }

    private boolean inheritsBase(ConfigFile file, ConfigFile base) {
        return base.path().getParent().equals(file.path().getParent())
                && file.path().getFileName().toString().startsWith("application-");
    }

    private List<Violation> checkFile(ConfigFile file, Optional<ConfigFile> inherited) {
        if (file.isNonProduction()) {
            return List.of();
        }
        List<Violation> findings = new ArrayList<>();
        Optional<ConfigProperty> datasource = file.productionValues(DATASOURCE_URL).stream().findFirst();
        if (datasource.isPresent() && !configured(file, inherited, POOL_SIZE) && mayUseHikari(file)) {
            findings.add(violation(file, datasource.get().line(),
                    "В настройках источника данных не найден " + POOL_SIZE + ". Если используется HikariCP,"
                            + " проверьте фактический размер пула с учётом переменных среды и лимита соединений БД."));
        }

        Optional<ConfigProperty> multipart = file.productionProperties().stream()
                .filter(property -> property.key().startsWith(MULTIPART_PREFIX))
                .findFirst();
        if (multipart.isPresent() && !configured(file, inherited, MAX_FILE_SIZE)
                && !alwaysDisabled(file)) {
            findings.add(violation(file, multipart.get().line(),
                    "Для загрузки файлов не найден " + MAX_FILE_SIZE
                            + ". Проверьте фактический предел размера с учётом профиля и переменных среды."));
        }
        return findings;
    }

    private boolean configured(ConfigFile file, Optional<ConfigFile> inherited, String key) {
        return hasLimit(file, key) || inherited.filter(base -> hasLimit(base, key)).isPresent();
    }

    private boolean hasLimit(ConfigFile file, String key) {
        return file.productionValues(key).stream().anyMatch(property -> !property.value().isBlank());
    }

    private boolean mayUseHikari(ConfigFile file) {
        List<ConfigProperty> types = file.productionValues(POOL_TYPE);
        return types.isEmpty() || types.stream().map(ConfigProperty::value).anyMatch(value ->
                value.isBlank() || value.contains("${") || value.endsWith("HikariDataSource"));
    }

    private boolean alwaysDisabled(ConfigFile file) {
        List<ConfigProperty> values = file.productionValues(MULTIPART_ENABLED);
        return !values.isEmpty() && values.stream().allMatch(property -> "false".equalsIgnoreCase(property.value()));
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}

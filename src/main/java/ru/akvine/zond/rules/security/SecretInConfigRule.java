package ru.akvine.zond.rules.security;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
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
import ru.akvine.zond.rules.files.GitIgnore;
import ru.akvine.zond.rules.support.privacy.CredentialLinks;
import ru.akvine.zond.rules.support.privacy.CredentialValues;
import ru.akvine.zond.rules.support.privacy.CredentialValues.Kind;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Component
public class SecretInConfigRule extends AbstractConfigRule implements ContextRule {
    private static final List<String> USER_KEYS = List.of("username", "user", "login", "user-name");

    @Override
    public String code() {
        return RuleCodes.SECRET_IN_CONFIG_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует файлы настроек и ищет пароли, токены и ключи, записанные открытым текстом";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return List.of();
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> result = new ArrayList<>();
        for (ConfigFile file : context.configFiles()) {
            result.addAll(checkConfig(file));
        }
        for (CredentialLinks.Finding item : CredentialLinks.linked(context)) {
            CredentialLinks.Location source = item.source();
            boolean ignored = GitIgnore.around(source.file()).isIgnored(source.file());
            String use = item.fallback() ? "запасное значение" : "значение";
            String message = "В настройке записан литерал. Через ссылку или привязку в коде он попадает в "
                    + use + " учётных данных. Проверьте конфигурацию и вынесите секрет в защищённый источник.";
            Confidence confidence = ignored || item.weak() ? Confidence.SUSPICION : Confidence.PROBABLE;
            ErrorLevel level = ignored ? ErrorLevel.MINOR : errorLevel();
            Violation report = new Violation(level, errorType(), code(), name(), source.file(), source.line(),
                    message, confidence);
            result.add(explainPaths() ? report.withSteps(item.path()) : report);
        }
        return result;
    }

    @Override
    public List<Violation> checkConfig(ConfigFile configFile) {
        // В профилях разработки и тестов учетные данные обычно ненастоящие: это и отдельные файлы
        // (application-dev.yml), и документы одного файла с условием on-profile
        List<Violation> violations = new ArrayList<>();
        Boolean ignored = null;
        for (ConfigProperty property : configFile.productionProperties()) {
            Kind kind = CredentialValues.forSetting(property.key(), property.value());
            if (kind == Kind.ABSENT) {
                continue;
            }
            // Файл закрыт .gitignore: так секреты и держат вне хранилища. Была ли копия файла добавлена в git до
            // появления этого правила, по папке не видно, поэтому находка остается, но только как подозрение
            if (ignored == null) {
                ignored = GitIgnore.around(configFile.path()).isIgnored(configFile.path());
            }
            if (ignored) {
                violations.add(violation(configFile, property.line(),
                        "Параметр '" + property.key() + "' содержит литерал в файле под правилом .gitignore."
                                + " Проверьте отслеживание через git ls-files и включение в ресурсы сборки."
                                + " Если это действующий секрет, подставляйте его при запуске.")
                        .withConfidence(Confidence.SUSPICION).withLevel(ErrorLevel.MINOR));
                continue;
            }
            String finding = kind == Kind.FALLBACK
                    ? "задано запасное значение секрета на случай отсутствия внешней настройки."
                    : "задан литерал, похожий на секрет.";
            Violation violation = violation(configFile, property.line(),
                    "У параметра '" + property.key() + "' " + finding
                            + " Проверьте попадание в репозиторий и сборку. Для рабочего значения используйте"
                            + " подстановку из защищённого источника при запуске.");
            // password, guest, postgres либо то же, что и имя пользователя рядом: с такими значениями идут готовые
            // образы баз и брокеров, и для рабочей среды их почти наверняка переопределяют
            violations.add(kind == Kind.DEFAULT || matchesUser(configFile, property)
                    ? violation.withConfidence(Confidence.SUSPICION)
                    : violation);
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.SECURITY;
    }

    private boolean matchesUser(ConfigFile configFile, ConfigProperty property) {
        String value = property.value().trim();
        // spring.rabbitmq.username=shop и spring.rabbitmq.password=shop
        int separator = property.key().lastIndexOf('.');
        String prefix = separator < 0 ? "" : property.key().substring(0, separator + 1);
        return USER_KEYS.stream()
                .map(key -> configFile.find(prefix + key))
                .flatMap(Optional::stream)
                .anyMatch(user -> user.value().trim().equalsIgnoreCase(value));
    }
}

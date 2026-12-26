package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.JdbcDatabases;
import ru.akvine.zond.rules.support.JdbcBatches;
import ru.akvine.zond.rules.support.Modules;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Проект пишет в базу пакетами, а в JDBC-адресе нет параметра, с которым драйвер отправляет пакет одним запросом.
 * Без него {@code executeBatch()} у PostgreSQL и MySQL экономит только на разборе запроса: строки по-прежнему
 * уходят по одной команде на строку.
 */
@Component
public class JdbcUrlWithoutBatchRewriteRule extends AbstractContextRule {
    /**
     * @param name    параметр драйвера
     * @param effect  что он меняет
     * @param limited true, если режим подходит не для всех таблиц и запросов
     */
    public record Option(String name, String effect, boolean limited) {
    }

    private static final Map<String, Option> OPTIONS = Map.of(
            JdbcDatabases.POSTGRES, new Option("reWriteBatchedInserts",
                    "драйвер может объединять совместимые INSERT в многострочную вставку", false),
            JdbcDatabases.MYSQL, new Option("rewriteBatchedStatements",
                    "драйвер может объединять строки совместимого пакета INSERT", false),
            JdbcDatabases.SQL_SERVER, new Option("useBulkCopyForBatchInsert",
                    "для части простых INSERT доступна массовая загрузка. Проверьте ограничения по типам"
                            + " колонок, триггерам и виду запроса", true));

    // spring.jpa.properties.hibernate.jdbc.batch_size=50
    private static final String HIBERNATE_BATCH_SIZE = "jdbc.batch_size";
    private static final Pattern BATCH_OF_MANY = Pattern.compile("\\s*0*(?:[2-9]|[1-9]\\d+)\\s*");

    @Override
    public String code() {
        return RuleCodes.JDBC_URL_WITHOUT_BATCH_REWRITE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует настройки и код и ищет JDBC-адрес PostgreSQL, MySQL или SQL Server без параметра пакетной"
                + " вставки (reWriteBatchedInserts, rewriteBatchedStatements, useBulkCopyForBatchInsert) в проекте,"
                + " который пишет в базу пакетами";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        Set<Path> writers = writers(context);
        if (writers.isEmpty()) {
            return List.of();
        }

        Modules modules = Modules.of(context.sources());
        List<Violation> violations = new ArrayList<>();
        Set<String> reported = new HashSet<>();
        JdbcRewriteOptions settings = new JdbcRewriteOptions(context);
        for (JdbcDatabases.Url url : JdbcDatabases.urls(context)) {
            Option option = OPTIONS.get(url.kind());
            if (option == null || writers.stream().allMatch(path -> modules.areSeparate(url.file(), path))
                    || settings.enabled(url, option.name()) || !reported.add(url.file() + ":" + url.line() + ":" + url.kind())) {
                continue;
            }
            Violation violation = violation(url.file(), url.line(),
                    "Для JDBC-адреса не найдено " + option.name() + "=true. В приложении есть пакетная запись."
                            + " Если через этот источник выполняются пакетные INSERT, измерьте эффект настройки. С ней "
                            + option.effect());
            violations.add(option.limited() ? violation.withConfidence(Confidence.SUSPICION) : violation);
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

    private Set<Path> writers(ScanContext context) {
        Set<Path> writers = new HashSet<>();
        for (SourceFile source : context.sources()) {
            if (!TestPaths.isTest(source.path()) && JdbcBatches.mayInsertMultipleRows(source)) {
                writers.add(source.path());
            }
        }
        for (ConfigFile file : context.configFiles()) {
            if (file.productionProperties().stream().anyMatch(property ->
                    property.key().replace('-', '_').contains(HIBERNATE_BATCH_SIZE)
                            && property.value() != null && BATCH_OF_MANY.matcher(property.value()).matches())) {
                writers.add(file.path());
            }
        }
        return writers;
    }
}

package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.MigrationDataFlow;
import ru.akvine.zond.rules.files.MigrationConsumers;
import ru.akvine.zond.rules.files.NewMigrationObjects;
import ru.akvine.zond.rules.files.SqlStatements;
import ru.akvine.zond.rules.support.MigrationHistory;
import ru.akvine.zond.rules.support.SqlLexer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class SqlDestructiveStatementRule extends AbstractContextRule {
    public enum StartupDatabase { UNKNOWN, MEMORY, PERSISTENT }

    private static final Set<String> DATASOURCE = Set.of("spring.datasource.url", "spring.datasource.jdbc-url");
    private static final Pattern STARTUP_DROP = Pattern.compile("(?i)^drop table if exists (\\w+)$");
    private static final Pattern STARTUP_CREATE = Pattern.compile("(?i)^create table (\\w+)\\s*\\(");
    private static final Pattern NAME_QUOTES = Pattern.compile("[\"`]");
    private static final Pattern DESTRUCTIVE = Pattern.compile("(?i)^(?:drop table|truncate)\\b");
    private static final Pattern ALTER = Pattern.compile("(?i)^alter table (?:if exists )?(?:only )?\\S+ (.+)$");
    private static final Pattern DROP = Pattern.compile(
            "(?i)^drop (?:column |(?!constraint\\b|index\\b|not null\\b|default\\b|identity\\b|primary\\b|foreign\\b|key\\b|check\\b))\\S+");
    private static final int SNIPPET_LENGTH = 60;
    // DROP TABLE IF EXISTS cards; CREATE TABLE cards (...): скрипт пересоздает схему (schema.sql), а не мигрирует данные
    // У HSQLDB и H2 условие пишут и после имени: DROP TABLE vets IF EXISTS
    private static final Pattern DROP_IF_EXISTS = Pattern.compile(
            "^drop\\s+table\\s+(?:if\\s+exists\\s+([\\w.\"`]+)|([\\w.\"`]+)\\s+if\\s+exists\\b).*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CREATE_TABLE =
            Pattern.compile("^create\\s+table\\s+(?:if\\s+not\\s+exists\\s+)?([\\w.\"`]+).*", Pattern.CASE_INSENSITIVE);

    @Override
    public String code() {
        return RuleCodes.SQL_DESTRUCTIVE_STATEMENT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует миграции (SQL и журналы Liquibase) и ищет команды, которые безвозвратно удаляют данные: DROP TABLE, DROP COLUMN, TRUNCATE";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        MigrationConsumers consumers = new MigrationConsumers(context);
        for (MigrationDataFlow.Migration migration : MigrationDataFlow.of(context)) {
            List<MigrationDataFlow.Step> steps = migration.steps();
            StartupDatabase database = startupDatabase(context, migration);
            Set<Integer> recreated = database == StartupDatabase.MEMORY ? initialized(context, migration.file()) : Set.of();
            for (int i = 0; i < steps.size(); i++) {
                MigrationDataFlow.Step step = steps.get(i);
                SqlStatements.Statement statement = step.statement();
                if (step.empty() || !destructive(statement.text()) || recreated.contains(i)
                        || database == StartupDatabase.UNKNOWN && isRecreated(statement.text(), migration, i)) {
                    continue;
                }
                String detail = migration.reloaded(i)
                        ? " Следующая вставка загружает набор заново. Проверьте, сохраняются ли пользовательские записи."
                        : " Проверьте, нужны ли прежние значения приложению, и сохраните их перед удалением.";
                violations.add(violation(migration.file(), statement.line(),
                        "'" + snippet(statement.text()) + "' может привести к потере данных существующей таблицы."
                                + step.evidence() + consumers(migration.file(), statement.text(), consumers) + detail));
            }
        }
        return MigrationHistory.soften(context, violations);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    public String consumers(Path migration, String sql, MigrationConsumers consumers) {
        String prefix = new NewMigrationObjects().prefix(sql);
        for (DbSchema.Change change : DbSchema.changes(sql)) {
            if (change.kind() == DbSchema.Kind.DROP_COLUMN || change.kind() == DbSchema.Kind.DROP_TABLE) {
                String column = change.kind() == DbSchema.Kind.DROP_TABLE ? "" : change.column();
                String table = prefix + change.table();
                return consumers.previous(migration, table, column) + consumers.find(migration, table, column)
                        .map(use -> " В текущем проекте это имя использует " + use + ".").orElse("");
            }
        }
        return "";
    }

    public boolean destructive(String sql) {
        if (DESTRUCTIVE.matcher(sql).find()) {
            return true;
        }
        Matcher alter = ALTER.matcher(sql);
        if (!alter.matches()) {
            return false;
        }
        for (String action : DbSchema.actions(SqlLexer.maskLiterals(alter.group(1)))) {
            if (DROP.matcher(action).find()) {
                return true;
            }
        }
        return false;
    }

    public String snippet(String text) {
        return text.length() <= SNIPPET_LENGTH ? text : text.substring(0, SNIPPET_LENGTH) + "...";
    }

    public StartupDatabase startupDatabase(ScanContext context, MigrationDataFlow.Migration migration) {
        if (!migration.setupScript() || !migration.file().getFileName().toString().equalsIgnoreCase("schema.sql")) {
            return StartupDatabase.UNKNOWN;
        }
        boolean configured = false;
        Path root = migration.file().getParent();
        for (ConfigFile file : context.configFiles()) {
            for (ConfigProperty property : file.productionProperties()) {
                if (!DATASOURCE.contains(property.key())) {
                    continue;
                }
                if (!property.value().startsWith("jdbc:h2:mem:") && !property.value().startsWith("jdbc:hsqldb:mem:")) {
                    return StartupDatabase.PERSISTENT;
                }
                if (Objects.equals(file.path().getParent(), root) && file.path().getFileName().toString()
                        .matches("application[.](properties|ya?ml)")) {
                    configured = true;
                }
            }
        }
        return configured ? StartupDatabase.MEMORY : StartupDatabase.UNKNOWN;
    }

    /** В начальной группе DROP порядок может быть обратным порядку создания из-за внешних ключей. */
    public Set<Integer> initialized(ScanContext context, Path file) {
        List<SqlStatements.Statement> statements = context.textFiles().stream().filter(f -> f.path().equals(file))
                .findFirst().map(SqlStatements::of).orElse(List.of());
        Map<String, Integer> positions = new HashMap<>();
        Set<Integer> restored = new HashSet<>();
        boolean creating = false;
        for (int i = 0; i < statements.size(); i++) {
            SqlStatements.Statement statement = statements.get(i);
            Matcher drop = STARTUP_DROP.matcher(statement.text());
            if (!creating && drop.matches()) {
                positions.put(normalize(drop.group(1)), i);
                continue;
            }
            Matcher create = STARTUP_CREATE.matcher(statement.text());
            if (!create.find()) {
                break;
            }
            creating = true;
            Integer index = positions.get(normalize(create.group(1)));
            if (index != null) {
                restored.add(index);
            }
        }
        return restored;
    }

    public boolean isRecreated(String statement, MigrationDataFlow.Migration migration, int index) {
        Matcher drop = DROP_IF_EXISTS.matcher(statement);
        if (!migration.setupScript() || !drop.matches() || !migration.hasNext(index)) {
            return false;
        }
        Matcher create = CREATE_TABLE.matcher(migration.steps().get(index + 1).statement().text());
        String name = normalize(drop.group(1) != null ? drop.group(1) : drop.group(2));
        return create.matches() && name.equals(normalize(create.group(1)));
    }

    public String normalize(String table) {
        return NAME_QUOTES.matcher(table).replaceAll("").toLowerCase(Locale.ROOT);
    }
}

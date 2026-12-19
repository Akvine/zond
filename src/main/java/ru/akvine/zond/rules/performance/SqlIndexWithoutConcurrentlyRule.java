package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.MigrationPlan;
import ru.akvine.zond.rules.files.MigrationCursor;
import ru.akvine.zond.rules.files.NewMigrationObjects;
import ru.akvine.zond.rules.files.PostgresMigrations;
import ru.akvine.zond.rules.files.SqlStatements;
import ru.akvine.zond.rules.support.MigrationHistory;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class SqlIndexWithoutConcurrentlyRule extends AbstractContextRule {
    private static final String IDENTIFIER = "(?:\"(?:[^\"]|\"\")++\"|[\\w$]+)";
    private static final Pattern CREATE_INDEX = Pattern.compile(
            "(?i)^create (?:unique )?index (concurrently )?(if not exists )?(?:" + IDENTIFIER
                    + " )?on (?:only )?(" + IDENTIFIER + "(?:\\." + IDENTIFIER + ")?)(?= |\\(|$)");

    @Override
    public String code() {
        return RuleCodes.SQL_INDEX_WITHOUT_CONCURRENTLY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует SQL-миграции и ищет создание индекса на существующей таблице без CONCURRENTLY (PostgreSQL)";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        PostgresMigrations application = PostgresMigrations.application(context);
        for (MigrationPlan.Script script : MigrationPlan.of(context).scripts()) {
            TextFile file = script.file();
            if (file.type() != TextFileType.SQL) {
                continue;
            }
            PostgresMigrations dialect = application.forFile(file);
            PostgresMigrations target = dialect;
            MigrationCursor cursor = new MigrationCursor(script);
            NewMigrationObjects created = new NewMigrationObjects();
            for (SqlStatements.Statement statement : cursor.statements()) {
                boolean next = cursor.advanceTo(statement.line());
                if (next) {
                    target = dialect.forChangeSet(file, cursor);
                }
                String sql = statement.text();
                created.begin(sql, next);
                if (target == PostgresMigrations.OTHER) {
                    continue;
                }
                for (DbSchema.Change change : DbSchema.changes(sql)) {
                    created.apply(change, sql);
                }
                Matcher index = CREATE_INDEX.matcher(sql);
                if (!index.find() || index.group(1) != null || created.createdTable(index.group(3))) {
                    continue;
                }
                boolean conditional = index.group(2) != null;
                String prefix = conditional ? "Если индекса ещё нет, его создание" : "Создание индекса";
                String message = prefix + " на '" + index.group(3) + "' без CONCURRENTLY в PostgreSQL"
                        + " задержит параллельную запись. Для занятой таблицы рассмотрите CREATE INDEX CONCURRENTLY"
                        + " отдельной миграцией вне транзакции";
                violations.add(violation(file.path(), statement.line(), message).withConfidence(
                        target == PostgresMigrations.POSTGRES ? Confidence.PROBABLE : Confidence.SUSPICION));
            }
        }
        return MigrationHistory.soften(context, violations);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}

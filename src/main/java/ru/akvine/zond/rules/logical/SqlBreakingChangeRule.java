package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.MigrationConsumers;
import ru.akvine.zond.rules.files.MigrationCursor;
import ru.akvine.zond.rules.files.NewMigrationObjects;
import ru.akvine.zond.rules.files.SqlStatements;
import ru.akvine.zond.rules.files.StringColumnHistory;
import ru.akvine.zond.rules.support.MigrationHistory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Component
public class SqlBreakingChangeRule extends AbstractContextRule {
    private static final String ADVICE = " При совместной работе разных версий сохраните старое имя до перехода"
            + " всех читателей на новую схему.";

    @Override
    public String code() {
        return RuleCodes.SQL_BREAKING_CHANGE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует миграции (SQL и журналы Liquibase) и ищет переименование таблиц и колонок и смену типа колонки, которые ломают работающую версию приложения";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        MigrationConsumers consumers = new MigrationConsumers(context);
        for (TextFile file : DbSchema.migrations(context)) {
            // Таблицу и колонку, созданные в этой же миграции, прежняя версия приложения еще не читает.
            // В журнале Liquibase миграция - это набор изменений: один файл копит их за все время
            NewMigrationObjects created = new NewMigrationObjects();
            MigrationCursor cursor = new MigrationCursor(file);
            StringColumnHistory history = new StringColumnHistory(file);
            for (SqlStatements.Statement statement : cursor.statements()) {
                created.begin(statement.text(), cursor.advanceTo(statement.line()));
                List<DbSchema.Change> changes = DbSchema.changes(statement.text());
                history.beginStatement(statement.text(), !changes.isEmpty());
                for (DbSchema.Change change : changes) {
                    boolean widening = history.apply(change, statement.text(), !cursor.condition().isEmpty());
                    boolean fresh = created.fresh(change, statement.text());
                    created.apply(change, statement.text());
                    if (fresh || widening) {
                        continue;
                    }
                    String table = created.prefix(statement.text()) + change.table();
                    String column = table + "." + change.column();
                    switch (change.kind()) {
                        case RENAME_TABLE -> violations.add(violation(file.path(), statement.line(),
                                "Таблица '" + table + "' переименована в '" + change.value() + "'." + ADVICE));
                        case RENAME_COLUMN -> violations.add(violation(file.path(), statement.line(),
                                "Колонка '" + column + "' переименована в '" + change.value() + "'."
                                        + references(file.path(), table, change, consumers) + ADVICE));
                        case CHANGE_TYPE -> violations.add(violation(file.path(), statement.line(),
                                "У колонки '" + column + "' меняется тип на '" + change.value() + "'."
                                        + consumers.find(file.path(), table, change.column())
                                        .map(site -> " Колонку использует " + site + ".").orElse("")
                                        + " Проверьте преобразование данных и совместимость работающих версий"
                                        + " приложения. На заполненной таблице возможна длительная блокировка.")
                                .withConfidence(Confidence.SUSPICION));
                        default -> { }
                    }
                }
            }
        }
        return MigrationHistory.soften(context, violations);
    }

    public String references(Path migration, String table, DbSchema.Change change, MigrationConsumers consumers) {
        Optional<String> old = consumers.find(migration, table, change.column());
        if (old.isPresent()) {
            return " В текущем проекте старое имя использует " + old.get() + ".";
        }
        return consumers.find(migration, table, change.value())
                .map(site -> " Новое имя уже использует " + site + ".").orElse("");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}

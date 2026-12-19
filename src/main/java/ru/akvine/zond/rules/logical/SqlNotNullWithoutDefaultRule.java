package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.MigrationDataFlow;
import ru.akvine.zond.rules.files.SqlStatements;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Component
public class SqlNotNullWithoutDefaultRule extends AbstractContextRule {
    private static final Pattern NOT_NULL = Pattern.compile("(?i)(?<!\\bis )\\bnot\\s+null\\b");
    private static final Pattern GENERATED = Pattern.compile(
            "(?i)\\b(generated|identity|serial|smallserial|bigserial|auto_increment)\\b");
    private static final Pattern DEFAULT = Pattern.compile("(?i)\\bdefault\\b");
    private static final Pattern DEFAULT_NULL = Pattern.compile("(?i)\\bdefault\\s*\\(*\\s*null\\b");

    @Override
    public String code() {
        return RuleCodes.SQL_NOT_NULL_WITHOUT_DEFAULT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует миграции (SQL и журналы Liquibase) и ищет добавление обязательной колонки без заполнения существующих строк";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (MigrationDataFlow.Migration migration : MigrationDataFlow.of(context)) {
            for (MigrationDataFlow.Step step : migration.steps()) {
                if (step.empty()) {
                    continue;
                }
                SqlStatements.Statement statement = step.statement();
                if (!step.missingFill().isEmpty()) {
                    violations.add(violation(migration.file(), statement.line(),
                            "Для новой колонки '" + step.missingFill() + "' задан NOT NULL без гарантии заполнения прежних строк."
                                    + step.evidence()
                                    + " На непустой таблице изменение может завершиться ошибкой."
                                    + " Заполните значения перед установкой ограничения"));
                }
                for (DbSchema.AddedColumn column : DbSchema.addedColumns(statement.text())) {
                    if (requiresBackfill(column.definition())) {
                        String defaultValue = DEFAULT_NULL.matcher(column.definition()).find()
                                ? "с DEFAULT NULL" : "без DEFAULT";
                        violations.add(violation(migration.file(), statement.line(),
                                "Колонка '" + column.column() + "' таблицы '" + column.table()
                                        + "' добавляется как NOT NULL " + defaultValue + "."
                                        + step.evidence() + " При наличии строк миграция может завершиться ошибкой."
                                        + " Задайте DEFAULT либо заполните колонку перед установкой NOT NULL"));
                    }
                }
            }
        }
        return violations;
    }

    public boolean requiresBackfill(String definition) {
        if (!NOT_NULL.matcher(definition).find() || GENERATED.matcher(definition).find()) {
            return false;
        }
        // DEFAULT NULL так же не заполнит существующие строки, как и отсутствие DEFAULT.
        return !DEFAULT.matcher(definition).find() || DEFAULT_NULL.matcher(definition).find();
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

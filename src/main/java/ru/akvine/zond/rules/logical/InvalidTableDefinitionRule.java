package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.Liquibase;
import ru.akvine.zond.rules.files.MigrationKeyChecks;
import ru.akvine.zond.rules.files.SqlStatements;
import ru.akvine.zond.rules.files.TableDefinitionChecks;
import ru.akvine.zond.rules.files.TextFiles;

import java.util.ArrayList;
import java.util.List;

@Component
public class InvalidTableDefinitionRule extends AbstractContextRule {
    @Override
    public String code() {
        return RuleCodes.INVALID_TABLE_DEFINITION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет дубли колонок, первичных ключей и имён ограничений, неизвестные колонки ключей "
                + "и несовпадение числа колонок внешнего ключа в SQL и Liquibase";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (TextFile file : context.textFiles()) {
            if (!TextFiles.isMigration(file)) {
                continue;
            }
            // Соседние наборы Liquibase могут выполняться на разных СУБД и при разных условиях.
            if (file.type() != TextFileType.SQL || Liquibase.isFormattedSql(file)) {
                for (SqlStatements.Statement statement : SqlStatements.of(file)) {
                    inspectDefinition(file, statement, violations);
                }
                continue;
            }
            MigrationKeyChecks checks = new MigrationKeyChecks();
            DbSchema.replay(List.of(file), (source, statement, schema, changes) -> {
                inspectDefinition(source, statement, violations);
                for (String error : checks.inspect(statement.text(), schema, changes)) {
                    violations.add(violation(source.path(), statement.line(), error));
                }
            });
        }
        return violations;
    }

    public void inspectDefinition(TextFile file, SqlStatements.Statement statement, List<Violation> violations) {
        String text = statement.text();
        if (text.regionMatches(true, 0, "create", 0, 6) || text.regionMatches(true, 0, "alter", 0, 5)) {
            for (String error : TableDefinitionChecks.inspect(text)) {
                violations.add(violation(file.path(), statement.line(), error));
            }
        }
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}

package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.MigrationPlan;
import ru.akvine.zond.rules.files.SetNullConstraints;
import ru.akvine.zond.rules.files.SqlStatements;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Component
public class ForeignKeySetNullConflictRule extends AbstractContextRule {
    private static final Pattern POSSIBLE_SET_NULL = Pattern.compile("(?i)\\bset\\b\\s*(?:null\\b|$|/\\*|--)");

    @Override
    public String code() {
        return RuleCodes.FOREIGN_KEY_SET_NULL_CONFLICT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет, может ли внешний ключ выполнить ON DELETE или ON UPDATE SET NULL с учётом NOT NULL";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        DbSchema schema = DbSchema.of(context);
        List<TextFile> files = schema.orderedMigrations();
        if (files.stream().flatMap(file -> file.lines().stream()).noneMatch(POSSIBLE_SET_NULL.asPredicate())) {
            return List.of();
        }
        SetNullConstraints constraints = new SetNullConstraints();
        for (MigrationPlan.Script script : schema.scripts()) {
            for (SqlStatements.Statement statement : script.statements()) {
                constraints.apply(script.file().path(), statement);
            }
        }
        List<Violation> violations = new ArrayList<>();
        for (SetNullConstraints.Conflict conflict : constraints.conflicts(schema)) {
            violations.add(violation(conflict.file(), conflict.line(),
                    "Внешний ключ с действием " + conflict.action() + " пытается записать NULL в обязательную колонку '"
                            + conflict.column() + "'. При наличии связанных строк операция с родительской записью завершится"
                            + " ошибкой. Согласуйте ограничение NOT NULL и действие внешнего ключа"));
        }
        return violations;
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

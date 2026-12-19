package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.MigrationDataFlow;
import ru.akvine.zond.rules.files.SqlStatements;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Component
public class SqlChangeWithoutWhereRule extends AbstractContextRule {
    private static final Pattern SET_CLAUSE = Pattern.compile("\\s+set\\s+|\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CHANGE = Pattern.compile("^(update|delete\\s+from|with)\\b.*", Pattern.CASE_INSENSITIVE);
    private static final Pattern DELETE = Pattern.compile("^delete\\s+from\\s+(\\S+)\\s*$", Pattern.CASE_INSENSITIVE);

    @Override
    public String code() {
        return RuleCodes.SQL_CHANGE_WITHOUT_WHERE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует миграции (SQL и журналы Liquibase) и ищет UPDATE и DELETE без условия WHERE";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (MigrationDataFlow.Migration migration : MigrationDataFlow.of(context)) {
            for (int index = 0; index < migration.steps().size(); index++) {
                MigrationDataFlow.Step step = migration.steps().get(index);
                SqlStatements.Statement statement = step.statement();
                String text = statement.text();
                if (step.empty() || step.backfill() || !CHANGE.matcher(text).matches()
                        || DELETE.matcher(text).matches() && migration.reloaded(index)) {
                    continue;
                }
                SqlTokens tokens = SqlTokens.parse(text);
                if (tokens.unrestrictedChange()) {
                    String change = text.substring(tokens.tokens().get(tokens.command()).start());
                    String condition = tokens.find(tokens.command() + 1, 0, "where") < 0
                            ? "без WHERE" : "с заведомо истинным WHERE";
                    violations.add(violation(migration.file(), statement.line(),
                            "'" + SET_CLAUSE.split(change, 2)[0] + "' " + condition
                                    + " может затронуть все строки таблицы. " + recommendation(tokens)));
                }
            }
        }
        return violations;
    }

    public String recommendation(SqlTokens sql) {
        int set = sql.find(sql.command() + 1, 0, "set");
        if (set >= 0 && sql.find(set + 1, 1, "select") >= 0) {
            return "Условие вложенной выборки не ограничивает внешний UPDATE."
                    + " Проверьте результат при отсутствии совпадений и объём изменяемых данных";
        }
        if (set >= 0 && sql.find(set + 1, 0, "replace") >= 0) {
            return "REPLACE вычисляется и для строк без искомого фрагмента."
                    + " При большом числе записей ограничьте набор изменяемых строк";
        }
        return "При большом объёме данных оцените длительность блокировок и возможность обновления частями";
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

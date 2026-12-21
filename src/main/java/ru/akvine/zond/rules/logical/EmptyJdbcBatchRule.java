package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.JdbcBatches;

import java.util.ArrayList;
import java.util.List;

@Component
public class EmptyJdbcBatchRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.EMPTY_JDBC_BATCH_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет вызовы NamedParameterJdbcTemplate.batchUpdate с заведомо пустым массивом параметров";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> findings = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (JdbcBatches.emptyNamedBatch(call)) {
                findings.add(violation(sourceFile, call.getName(),
                        "В batchUpdate передан пустой массив параметров. NamedParameterJdbcTemplate вернёт"
                                + " пустой массив счётчиков без выполнения SQL. Для одного запроса используйте"
                                + " update с подходящими параметрами, для пакета передайте строки данных."));
            }
        }
        return findings;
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

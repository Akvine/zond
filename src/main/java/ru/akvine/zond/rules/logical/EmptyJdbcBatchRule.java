package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.JdbcBatchRows;
import ru.akvine.zond.rules.support.JdbcBatchSetter;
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
        return "Ищет вызовы Spring JDBC batchUpdate с заведомо пустым набором строк";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> findings = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (JdbcBatchRows.empty(call)) {
                if (JdbcBatchSetter.of(call).isPresent()) {
                    findings.add(violation(sourceFile, call.getName(),
                            "Метод getBatchSize() возвращает неположительное число. JdbcTemplate не вызовет"
                                    + " setValues и не отправит ни одной строки. Проверьте размер пакета."));
                    continue;
                }
                String template = call.getScope().filter(JdbcBatches::isNamedTemplate).isPresent()
                        ? "пустой массив параметров. NamedParameterJdbcTemplate"
                        : "пустой список строк. JdbcTemplate";
                findings.add(violation(sourceFile, call.getName(),
                        "В batchUpdate передан " + template + " вернёт"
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

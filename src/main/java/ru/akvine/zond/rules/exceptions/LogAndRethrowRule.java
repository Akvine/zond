package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ThrowStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Loggers;

import java.util.ArrayList;
import java.util.List;

@Component
public class LogAndRethrowRule extends AbstractRule {

    @Override
    public String code() {
        return RuleCodes.LOG_AND_RETHROW_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет catch, который записывает исключение в лог и тут же пробрасывает его дальше";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (CatchClause clause : sourceFile.nodesOf(CatchClause.class)) {
            if (clause.getBody().findFirst(ThrowStmt.class).isEmpty()
                    || clause.getBody().findFirst(MethodCallExpr.class, call ->
                            Loggers.isEnabledLevel(call) && Loggers.isLogCall(call)).isEmpty()) {
                continue;
            }
            String caught = clause.getParameter().getNameAsString();
            new ExceptionCauses(clause).logBeforeRethrow().ifPresent(logCall -> violations.add(
                    violation(sourceFile, logCall, "Исключение '" + caught
                            + "' уже записано в лог и передаётся дальше. Если вызывающий код тоже его запишет,"
                            + " стек появится в журнале дважды. Оставьте запись в одном обработчике.")));
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.EXCEPTION;
    }
}

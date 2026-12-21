package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ThrowStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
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
        return "Сканирует код и ищет catch, где на одном пути исключение попадает в лог и пробрасывается дальше";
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
            new ExceptionCauses(clause).loggedFailure()
                    .ifPresent(log -> violations.add(report(sourceFile, log, caught)));
        }
        return violations;
    }

    private Violation report(SourceFile file, ExceptionCauses.LoggedFailure log, String caught) {
        if (log.alsoHandledHere()) {
            return violation(file, log.site(), "Исключение '" + caught + "' пробрасывается только на части путей."
                    + " Сохраните запись для локальной обработки. На ветви проброса проверьте дублирование у вызывающего кода.")
                    .withConfidence(Confidence.SUSPICION);
        }
        return violation(file, log.site(), "Сведения об исключении '" + caught
                + "' записаны в лог и передаются дальше. Если вызывающий код тоже пишет стек,"
                + " проверьте, можно ли оставить одну запись и сохранить контекст ошибки.");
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

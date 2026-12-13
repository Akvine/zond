package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.stmt.TryStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class FutureTimeoutDoesNotStopWorkRule extends EnterpriseRule {
    public FutureTimeoutDoesNotStopWorkRule() {
        super(RuleCodes.FUTURE_TIMEOUT_DOES_NOT_STOP_WORK_RULE_CODE,
                "По таймауту запущена повторная запись, пока исходная задача может работать",
                ErrorLevel.CRITICAL, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("get").filter(c -> c.getArguments().size() == 2).forEach(wait ->
                wait.getScope().flatMap(LocalTypes::findInitializer).filter(Expression::isMethodCallExpr)
                        .map(Expression::asMethodCallExpr).filter(Evidence::asyncCall).ifPresent(task ->
                                wait.findAncestor(TryStmt.class).stream().flatMap(t -> t.getCatchClauses().stream())
                                        .filter(c -> c.getParameter().getTypeAsString().contains("TimeoutException"))
                                        .filter(c -> inside(c).noneMatch(v -> named(v, "cancel") && receiver(v).equals(receiver(wait))))
                                        .filter(c -> inside(task).filter(Evidence::longRunning).anyMatch(write ->
                                                inside(c).anyMatch(v -> v.equals(write))))
                                        .forEach(c -> scan.report(wait, "Повтор в обработчике TimeoutException может продублировать запись"))));
    }
}

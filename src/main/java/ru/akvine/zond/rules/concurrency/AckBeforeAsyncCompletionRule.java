package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.expr.LambdaExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AsyncFacts;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.StageSuccess;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class AckBeforeAsyncCompletionRule extends EnterpriseRule {
    public AckBeforeAsyncCompletionRule() {
        super(RuleCodes.ACK_BEFORE_ASYNC_COMPLETION_RULE_CODE,
                "Сообщение подтверждается до завершения фоновой обработки",
                ErrorLevel.CRITICAL, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        scan.methods().filter(Messaging::isListener).forEach(m -> Messaging.acknowledgment(m).ifPresent(ack ->
                inside(m).filter(c -> named(c, "acknowledge", "basicAck") && receiver(c).equals(ack.getNameAsString())
                        && !CodeContexts.isDeferred(c) && c.findAncestor(LambdaExpr.class).isEmpty())
                        .forEach(c -> inside(m).filter(task -> before(task, c) && !CodeContexts.isDeferred(task)
                                && task.getArguments().stream().anyMatch(a -> m.getParameters().stream()
                                .anyMatch(p -> p != ack && uses(a, p.getNameAsString())))
                                && AsyncFacts.asynchronous(scan, task) && !StageSuccess.awaited(task, c))
                                .findFirst().ifPresent(task -> scan.report(c, "Проверьте успешное завершение " + task.getNameAsString()
                                        + " перед подтверждением")))));
    }
}

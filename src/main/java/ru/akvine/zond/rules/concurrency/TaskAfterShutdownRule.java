package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.concurrent.ExecutorSubmissions;

@Component
public class TaskAfterShutdownRule extends EnterpriseRule {
    public TaskAfterShutdownRule() {
        super(RuleCodes.TASK_AFTER_SHUTDOWN_RULE_CODE,
                "Задача отправляется в остановленный пул",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ExecutorSubmissions.report(scan, ExecutorSubmissions.Kind.STOPPED,
                "Передайте задачу до закрытия пула или выберите действующего исполнителя");
    }
}

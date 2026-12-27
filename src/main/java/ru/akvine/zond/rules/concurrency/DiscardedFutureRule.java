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
public class DiscardedFutureRule extends EnterpriseRule {
    public DiscardedFutureRule() {
        super(RuleCodes.DISCARDED_FUTURE_RULE_CODE,
                "Политика отказа пула оставляет Future без результата",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ExecutorSubmissions.report(scan, ExecutorSubmissions.Kind.UNFINISHED,
                "Получатель может ждать бесконечно. Отменяйте отклонённую задачу или сообщайте об отказе");
    }
}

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
public class DiscardOldestOnHandoffRule extends EnterpriseRule {
    public DiscardOldestOnHandoffRule() {
        super(RuleCodes.DISCARD_OLDEST_ON_HANDOFF_RULE_CODE,
                "DiscardOldestPolicy повторяет отклонённую задачу в пуле без очереди",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ExecutorSubmissions.report(scan, ExecutorSubmissions.Kind.HANDOFF,
                "При перегрузке удалять нечего, повторная отправка может привести к переполнению стека");
    }
}

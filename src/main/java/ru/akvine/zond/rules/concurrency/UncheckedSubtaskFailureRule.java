package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.concurrent.StructuredResults;

@Component
public class UncheckedSubtaskFailureRule extends EnterpriseRule {
    public UncheckedSubtaskFailureRule() {
        super(RuleCodes.UNCHECKED_SUBTASK_FAILURE_RULE_CODE,
                "Результат подзадачи читается без обработки ошибки группы",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        StructuredResults.inspect(scan);
    }
}

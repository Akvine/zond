package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.TaskInterleavings;
import ru.akvine.zond.rules.support.Review;

@Component
public class UnorderedSharedAccessRule extends EnterpriseRule {
    public UnorderedSharedAccessRule() {
        super(RuleCodes.UNORDERED_SHARED_ACCESS_RULE_CODE,
                "Конфликт обращений к общему полю из параллельных задач",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        TaskInterleavings.inspect(scan, TaskInterleavings.Kind.RACE);
    }
}

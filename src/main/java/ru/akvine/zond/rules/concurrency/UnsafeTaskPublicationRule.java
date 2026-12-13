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
public class UnsafeTaskPublicationRule extends EnterpriseRule {
    public UnsafeTaskPublicationRule() {
        super(RuleCodes.UNSAFE_TASK_PUBLICATION_RULE_CODE,
                "Публикация данных через флаг без гарантии видимости",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        TaskInterleavings.inspect(scan, TaskInterleavings.Kind.PUBLICATION);
    }
}

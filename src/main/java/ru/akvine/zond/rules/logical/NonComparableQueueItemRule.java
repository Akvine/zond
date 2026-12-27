package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.algorithms.HeapItems;

@Component
public class NonComparableQueueItemRule extends EnterpriseRule {
    public NonComparableQueueItemRule() {
        super(RuleCodes.NON_COMPARABLE_QUEUE_ITEM_RULE_CODE,
                "Добавление несравнимого элемента в очередь с естественным порядком",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        HeapItems.inspect(scan);
    }
}

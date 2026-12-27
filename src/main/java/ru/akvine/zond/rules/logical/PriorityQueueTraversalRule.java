package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.algorithms.HeapOrder;

@Component
public class PriorityQueueTraversalRule extends EnterpriseRule {
    public PriorityQueueTraversalRule() {
        super(RuleCodes.PRIORITY_QUEUE_TRAVERSAL_RULE_CODE,
                "Выбор позиции при обходе очереди с приоритетом без сортировки",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        HeapOrder.inspect(scan);
    }
}

package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.algorithms.QueueIteration;

@Component
public class MovingQueueSizeRule extends EnterpriseRule {
    public MovingQueueSizeRule() {
        super(RuleCodes.MOVING_QUEUE_SIZE_RULE_CODE,
                "Граница счётного цикла меняется при извлечении или добавлении элементов той же очереди",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        QueueIteration.inspect(scan);
    }
}

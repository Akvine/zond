package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.algorithms.SharedCells;

@Component
public class SharedMutableFillRule extends EnterpriseRule {
    public SharedMutableFillRule() {
        super(RuleCodes.SHARED_MUTABLE_FILL_RULE_CODE,
                "Заполнение нескольких позиций ссылкой на один изменяемый объект с последующей записью",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        SharedCells.inspect(scan);
    }
}

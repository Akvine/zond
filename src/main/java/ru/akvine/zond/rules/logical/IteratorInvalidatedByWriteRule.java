package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.iteration.IteratorChecks;

@Component
public class IteratorInvalidatedByWriteRule extends EnterpriseRule {
    public IteratorInvalidatedByWriteRule() {
        super(RuleCodes.ITERATOR_INVALIDATED_BY_WRITE_RULE_CODE,
                "Находит работу с итератором после структурного изменения исходной коллекции",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        IteratorChecks.inspect(scan, IteratorChecks.Kind.INVALIDATED);
    }
}

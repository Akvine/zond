package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ServiceBoundaries;
import ru.akvine.zond.rules.support.Review;

@Component
public class CircularPropertyReferenceRule extends EnterpriseRule {
    public CircularPropertyReferenceRule() {
        super(RuleCodes.CIRCULAR_PROPERTY_REFERENCE_RULE_CODE,
                "Циклическая подстановка обязательного свойства Spring",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        ServiceBoundaries.inspect(scan, ServiceBoundaries.Kind.CIRCULAR_PROPERTY_REFERENCE);
    }
}

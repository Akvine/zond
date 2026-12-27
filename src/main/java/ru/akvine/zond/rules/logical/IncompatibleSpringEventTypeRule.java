package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.events.SpringEventChecks;

@Component
public class IncompatibleSpringEventTypeRule extends EnterpriseRule {
    public IncompatibleSpringEventTypeRule() {
        super(RuleCodes.INCOMPATIBLE_SPRING_EVENT_TYPE_RULE_CODE,
                "Проверяет совместимость всех объявленных типов события с параметром слушателя",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        SpringEventChecks.inspect(scan, SpringEventChecks.Kind.INCOMPATIBLE);
    }
}

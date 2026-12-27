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
public class RepublishedSpringEventRule extends EnterpriseRule {
    public RepublishedSpringEventRule() {
        super(RuleCodes.REPUBLISHED_SPRING_EVENT_RULE_CODE,
                "Находит повторную публикацию того же типа события через результат слушателя",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        SpringEventChecks.inspect(scan, SpringEventChecks.Kind.REPEAT);
    }
}

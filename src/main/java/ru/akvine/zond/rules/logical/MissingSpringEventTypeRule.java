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
public class MissingSpringEventTypeRule extends EnterpriseRule {
    public MissingSpringEventTypeRule() {
        super(RuleCodes.MISSING_SPRING_EVENT_TYPE_RULE_CODE,
                "Находит слушатели Spring без параметра и без объявленного типа события",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        SpringEventChecks.inspect(scan, SpringEventChecks.Kind.MISSING);
    }
}

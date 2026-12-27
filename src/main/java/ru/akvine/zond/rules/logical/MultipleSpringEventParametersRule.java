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
public class MultipleSpringEventParametersRule extends EnterpriseRule {
    public MultipleSpringEventParametersRule() {
        super(RuleCodes.MULTIPLE_SPRING_EVENT_PARAMETERS_RULE_CODE,
                "Находит слушатели Spring с несколькими параметрами",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        SpringEventChecks.inspect(scan, SpringEventChecks.Kind.MANY);
    }
}

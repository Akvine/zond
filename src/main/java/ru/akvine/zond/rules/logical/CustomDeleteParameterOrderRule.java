package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.hibernate.DeleteBindings;

@Component
public class CustomDeleteParameterOrderRule extends EnterpriseRule {
    public CustomDeleteParameterOrderRule() {
        super(RuleCodes.CUSTOM_DELETE_PARAMETER_ORDER_RULE_CODE,
                "В @SQLDelete нарушен порядок привязки идентификатора и версии",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        DeleteBindings.inspect(scan, true);
    }
}

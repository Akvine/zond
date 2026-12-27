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
public class CustomDeleteParameterCountRule extends EnterpriseRule {
    public CustomDeleteParameterCountRule() {
        super(RuleCodes.CUSTOM_DELETE_PARAMETER_COUNT_RULE_CODE,
                "Количество параметров @SQLDelete не соответствует отображению сущности",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        DeleteBindings.inspect(scan, false);
    }
}

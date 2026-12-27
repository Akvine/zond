package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.web.CorsPolicies;

@Component
public class IncompatibleCorsConfigurationRule extends EnterpriseRule {
    public IncompatibleCorsConfigurationRule() {
        super(RuleCodes.INCOMPATIBLE_CORS_CONFIGURATION_RULE_CODE,
                "Конфликт настроек CORS в Spring",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CorsPolicies.incompatible(scan);
    }
}

package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.ActuatorChecks;

@Component
public class ActuatorAdditionalPathRule extends EnterpriseRule {
    public ActuatorAdditionalPathRule() {
        super(RuleCodes.ACTUATOR_ADDITIONAL_PATH_RULE_CODE,
                "Некорректный дополнительный путь группы здоровья Spring Boot",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ActuatorChecks.inspect(scan, ActuatorChecks.Kind.ALIAS);
    }
}

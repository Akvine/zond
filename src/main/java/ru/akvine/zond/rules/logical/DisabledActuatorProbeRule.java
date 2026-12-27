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
public class DisabledActuatorProbeRule extends EnterpriseRule {
    public DisabledActuatorProbeRule() {
        super(RuleCodes.DISABLED_ACTUATOR_PROBE_RULE_CODE,
                "В манифесте указан отключённый HTTP-адрес проверки Actuator",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ActuatorChecks.inspect(scan, ActuatorChecks.Kind.DISABLED);
    }
}

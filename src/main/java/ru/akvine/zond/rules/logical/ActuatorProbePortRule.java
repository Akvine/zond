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
public class ActuatorProbePortRule extends EnterpriseRule {
    public ActuatorProbePortRule() {
        super(RuleCodes.ACTUATOR_PROBE_PORT_RULE_CODE,
                "Порт Kubernetes расходится с настройками Actuator",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ActuatorChecks.inspect(scan, ActuatorChecks.Kind.PORT);
    }
}

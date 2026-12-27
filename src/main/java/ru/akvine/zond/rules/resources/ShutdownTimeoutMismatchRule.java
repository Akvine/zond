package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.ActuatorChecks;

@Component
public class ShutdownTimeoutMismatchRule extends EnterpriseRule {
    public ShutdownTimeoutMismatchRule() {
        super(RuleCodes.SHUTDOWN_TIMEOUT_MISMATCH_RULE_CODE,
                "Период остановки Kubernetes короче таймаута фазы завершения Spring",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ActuatorChecks.inspect(scan, ActuatorChecks.Kind.SHUTDOWN);
    }
}

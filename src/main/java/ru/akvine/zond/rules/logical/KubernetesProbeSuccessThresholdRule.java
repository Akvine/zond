package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.KubeProbes;

@Component
public class KubernetesProbeSuccessThresholdRule extends EnterpriseRule {
    public KubernetesProbeSuccessThresholdRule() {
        super(RuleCodes.KUBERNETES_PROBE_SUCCESS_THRESHOLD_RULE_CODE,
                "Порог успешных проверок liveness или startup должен равняться единице",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KubeProbes.inspect(scan, KubeProbes.Kind.SUCCESS);
    }
}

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
public class KubernetesProbeTimingRule extends EnterpriseRule {
    public KubernetesProbeTimingRule() {
        super(RuleCodes.KUBERNETES_PROBE_TIMING_RULE_CODE,
                "Неверное значение времени или порога в проверке Kubernetes",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KubeProbes.inspect(scan, KubeProbes.Kind.TIME);
    }
}

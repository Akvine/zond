package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.KubeResources;

@Component
public class KubernetesCpuPrecisionRule extends EnterpriseRule {
    public KubernetesCpuPrecisionRule() {
        super(RuleCodes.KUBERNETES_CPU_PRECISION_RULE_CODE,
                "Точность количества CPU выше одного миллиядра",
                ErrorLevel.MINOR, ErrorType.RESOURCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        KubeResources.inspect(scan, KubeResources.Kind.CPU);
    }
}

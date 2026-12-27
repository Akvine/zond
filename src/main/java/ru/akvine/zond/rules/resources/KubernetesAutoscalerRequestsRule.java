package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.KubeWorkloads;

@Component
public class KubernetesAutoscalerRequestsRule extends EnterpriseRule {
    public KubernetesAutoscalerRequestsRule() {
        super(RuleCodes.KUBERNETES_AUTOSCALER_REQUESTS_RULE_CODE,
                "Ищет отсутствие requests у контейнеров с масштабированием по Utilization",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        KubeWorkloads.inspect(scan, KubeWorkloads.Kind.UTILIZATION);
    }
}

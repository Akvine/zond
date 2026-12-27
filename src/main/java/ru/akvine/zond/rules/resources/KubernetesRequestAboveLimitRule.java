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
public class KubernetesRequestAboveLimitRule extends EnterpriseRule {
    public KubernetesRequestAboveLimitRule() {
        super(RuleCodes.KUBERNETES_REQUEST_ABOVE_LIMIT_RULE_CODE,
                "Запрос ресурса превышает лимит в той же области Kubernetes",
                ErrorLevel.CRITICAL, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KubeResources.inspect(scan, KubeResources.Kind.ORDER);
    }
}

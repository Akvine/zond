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
public class KubernetesMemoryInMillibytesRule extends EnterpriseRule {
    public KubernetesMemoryInMillibytesRule() {
        super(RuleCodes.KUBERNETES_MEMORY_IN_MILLIBYTES_RULE_CODE,
                "Запрос памяти указан в долях байта",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KubeResources.inspect(scan, KubeResources.Kind.MILLI);
    }
}

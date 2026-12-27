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
public class KubernetesInitContainerProbeRule extends EnterpriseRule {
    public KubernetesInitContainerProbeRule() {
        super(RuleCodes.KUBERNETES_INIT_CONTAINER_PROBE_RULE_CODE,
                "Проверка или хук задан для завершаемого init-контейнера",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KubeProbes.inspect(scan, KubeProbes.Kind.INIT);
    }
}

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
public class UnresolvedKubernetesProbePortRule extends EnterpriseRule {
    public UnresolvedKubernetesProbePortRule() {
        super(RuleCodes.UNRESOLVED_KUBERNETES_PROBE_PORT_RULE_CODE,
                "Проверка ссылается на отсутствующее имя порта контейнера",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KubeProbes.inspect(scan, KubeProbes.Kind.REFERENCE);
    }
}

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
public class KubernetesProbePortRule extends EnterpriseRule {
    public KubernetesProbePortRule() {
        super(RuleCodes.KUBERNETES_PROBE_PORT_RULE_CODE,
                "Порт проверки контейнера отсутствует или имеет неверный тип или значение",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KubeProbes.inspect(scan, KubeProbes.Kind.PORT);
    }
}

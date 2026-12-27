package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.KubeWorkloads;

@Component
public class KubernetesSelectorExpressionRule extends EnterpriseRule {
    public KubernetesSelectorExpressionRule() {
        super(RuleCodes.KUBERNETES_SELECTOR_EXPRESSION_RULE_CODE,
                "Ищет недопустимые условия matchExpressions селектора подов",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KubeWorkloads.inspect(scan, KubeWorkloads.Kind.EXPRESSION);
    }
}

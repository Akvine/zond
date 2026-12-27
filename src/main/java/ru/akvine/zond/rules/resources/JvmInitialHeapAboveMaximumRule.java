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
public class JvmInitialHeapAboveMaximumRule extends EnterpriseRule {
    public JvmInitialHeapAboveMaximumRule() {
        super(RuleCodes.JVM_INITIAL_HEAP_ABOVE_MAXIMUM_RULE_CODE,
                "Начальный размер кучи JVM превышает её максимум",
                ErrorLevel.CRITICAL, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KubeResources.inspect(scan, KubeResources.Kind.INITIAL);
    }
}

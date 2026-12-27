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
public class JvmHeapExceedsContainerMemoryRule extends EnterpriseRule {
    public JvmHeapExceedsContainerMemoryRule() {
        super(RuleCodes.JVM_HEAP_EXCEEDS_CONTAINER_MEMORY_RULE_CODE,
                "Максимальная куча JVM достигает лимита памяти контейнера",
                ErrorLevel.CRITICAL, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KubeResources.inspect(scan, KubeResources.Kind.HEAP);
    }
}

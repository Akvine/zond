package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.ComposeChecks;

@Component
public class ComposeHeapExceedsMemoryRule extends EnterpriseRule {
    public ComposeHeapExceedsMemoryRule() {
        super(RuleCodes.COMPOSE_HEAP_EXCEEDS_MEMORY_RULE_CODE,
                "Сравнивает реальный предел кучи JVM с ограничением памяти сервиса Compose",
                ErrorLevel.CRITICAL, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ComposeChecks.inspect(scan, ComposeChecks.Kind.HEAP);
    }
}

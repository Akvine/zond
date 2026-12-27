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
public class ComposeHeapOrderRule extends EnterpriseRule {
    public ComposeHeapOrderRule() {
        super(RuleCodes.COMPOSE_HEAP_ORDER_RULE_CODE,
                "Ищет начальную кучу больше максимальной в настройках сервиса Compose",
                ErrorLevel.CRITICAL, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ComposeChecks.inspect(scan, ComposeChecks.Kind.INITIAL);
    }
}

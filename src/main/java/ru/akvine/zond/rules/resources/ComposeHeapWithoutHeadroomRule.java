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
public class ComposeHeapWithoutHeadroomRule extends EnterpriseRule {
    public ComposeHeapWithoutHeadroomRule() {
        super(RuleCodes.COMPOSE_HEAP_WITHOUT_HEADROOM_RULE_CODE,
                "У сервиса Compose лимит памяти совпадает с максимумом кучи JVM",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ComposeChecks.inspect(scan, ComposeChecks.Kind.HEADROOM);
    }
}

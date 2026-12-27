package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.ComposeChecks;

@Component
public class ComposeServiceSourceRule extends EnterpriseRule {
    public ComposeServiceSourceRule() {
        super(RuleCodes.COMPOSE_SERVICE_SOURCE_RULE_CODE,
                "В полном описании сервиса Compose отсутствует образ и сборка",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ComposeChecks.inspect(scan, ComposeChecks.Kind.SOURCE);
    }
}

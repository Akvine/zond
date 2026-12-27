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
public class ComposeWatchTargetRule extends EnterpriseRule {
    public ComposeWatchTargetRule() {
        super(RuleCodes.COMPOSE_WATCH_TARGET_RULE_CODE,
                "Ищет правило разработки Compose без обязательного пути назначения",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ComposeChecks.inspect(scan, ComposeChecks.Kind.WATCH);
    }
}

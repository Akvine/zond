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
public class ComposeInconsistentLimitsRule extends EnterpriseRule {
    public ComposeInconsistentLimitsRule() {
        super(RuleCodes.COMPOSE_INCONSISTENT_LIMITS_RULE_CODE,
                "Проверяет согласованность CPU, памяти и числа процессов в настройках Compose и deploy.resources",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ComposeChecks.inspect(scan, ComposeChecks.Kind.LIMIT);
    }
}

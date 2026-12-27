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
public class ComposeDisabledHealthDependencyRule extends EnterpriseRule {
    public ComposeDisabledHealthDependencyRule() {
        super(RuleCodes.COMPOSE_DISABLED_HEALTH_DEPENDENCY_RULE_CODE,
                "Ищет ожидание service_healthy при явно отключённой проверке здоровья",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ComposeChecks.inspect(scan, ComposeChecks.Kind.DISABLED);
    }
}

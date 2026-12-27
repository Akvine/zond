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
public class ComposeVariableInterpolationRule extends EnterpriseRule {
    public ComposeVariableInterpolationRule() {
        super(RuleCodes.COMPOSE_VARIABLE_INTERPOLATION_RULE_CODE,
                "Ищет подстановку JAVA_OPTS на стороне Compose при определении переменной только в контейнере",
                ErrorLevel.MINOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ComposeChecks.inspect(scan, ComposeChecks.Kind.DOLLAR);
    }
}

package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.JvmCompatibility;

@Component
public class LockedAotOptionRule extends EnterpriseRule {
    public LockedAotOptionRule() {
        super(RuleCodes.LOCKED_AOT_OPTION_RULE_CODE,
                "Проверяет порядок экспериментальных параметров AOT при запуске JVM",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        JvmCompatibility.inspect(scan, JvmCompatibility.Kind.EXPERIMENTAL);
    }
}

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
public class RemovedHotSpotOptionRule extends EnterpriseRule {
    public RemovedHotSpotOptionRule() {
        super(RuleCodes.REMOVED_HOT_SPOT_OPTION_RULE_CODE,
                "Проверяет совместимость устаревших параметров HotSpot с версией JVM в контейнере",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        JvmCompatibility.inspect(scan, JvmCompatibility.Kind.REMOVED_FLAG);
    }
}

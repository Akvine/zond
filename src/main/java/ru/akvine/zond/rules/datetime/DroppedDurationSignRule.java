package ru.akvine.zond.rules.datetime;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.time.DurationParts;

@Component
public class DroppedDurationSignRule extends EnterpriseRule {
    public DroppedDurationSignRule() {
        super(RuleCodes.DROPPED_DURATION_SIGN_RULE_CODE,
                "При сборке длительности учитывается только один знак",
                ErrorLevel.MAJOR, ErrorType.DATE_AND_TIME, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        DurationParts.sign(scan);
    }
}

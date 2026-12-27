package ru.akvine.zond.rules.datetime;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.time.TemporalContracts;

@Component
public class LocalTimeInClockGapRule extends EnterpriseRule {
    public LocalTimeInClockGapRule() {
        super(RuleCodes.LOCAL_TIME_IN_CLOCK_GAP_RULE_CODE,
                "Локальное время автоматически сдвигается при переводе часов",
                ErrorLevel.MAJOR, ErrorType.DATE_AND_TIME, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        TemporalContracts.gap(scan);
    }
}

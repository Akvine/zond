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
public class UnsupportedTemporalUnitRule extends EnterpriseRule {
    public UnsupportedTemporalUnitRule() {
        super(RuleCodes.UNSUPPORTED_TEMPORAL_UNIT_RULE_CODE,
                "Операция времени использует неподдерживаемую единицу или календарный тип",
                ErrorLevel.MAJOR, ErrorType.DATE_AND_TIME, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        TemporalContracts.unsupported(scan);
    }
}

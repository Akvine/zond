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
public class InvalidTemporalLiteralRule extends EnterpriseRule {
    public InvalidTemporalLiteralRule() {
        super(RuleCodes.INVALID_TEMPORAL_LITERAL_RULE_CODE,
                "Константа не соответствует формату даты или времени java.time",
                ErrorLevel.MAJOR, ErrorType.DATE_AND_TIME, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        TemporalContracts.literal(scan);
    }
}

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
public class UnpaddedFractionalSecondsRule extends EnterpriseRule {
    public UnpaddedFractionalSecondsRule() {
        super(RuleCodes.UNPADDED_FRACTIONAL_SECONDS_RULE_CODE,
                "Дробная часть секунд теряет ведущие нули",
                ErrorLevel.MAJOR, ErrorType.DATE_AND_TIME, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        DurationParts.fractionalText(scan);
    }
}

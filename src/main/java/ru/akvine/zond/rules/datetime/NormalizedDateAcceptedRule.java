package ru.akvine.zond.rules.datetime;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.time.CalendarValidation;

@Component
public class NormalizedDateAcceptedRule extends EnterpriseRule {
    public NormalizedDateAcceptedRule() {
        super(RuleCodes.NORMALIZED_DATE_ACCEPTED_RULE_CODE,
                "Проверка календарной даты допускает автоматическое исправление",
                ErrorLevel.MAJOR, ErrorType.DATE_AND_TIME, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CalendarValidation.normalization(scan);
    }
}

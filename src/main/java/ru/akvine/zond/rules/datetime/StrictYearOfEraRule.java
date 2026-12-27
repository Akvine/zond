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
public class StrictYearOfEraRule extends EnterpriseRule {
    public StrictYearOfEraRule() {
        super(RuleCodes.STRICT_YEAR_OF_ERA_RULE_CODE,
                "Строгий разбор даты не определяет год без эры",
                ErrorLevel.MAJOR, ErrorType.DATE_AND_TIME, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CalendarValidation.strictYear(scan);
    }
}

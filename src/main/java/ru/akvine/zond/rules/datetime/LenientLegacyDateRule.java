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
public class LenientLegacyDateRule extends EnterpriseRule {
    public LenientLegacyDateRule() {
        super(RuleCodes.LENIENT_LEGACY_DATE_RULE_CODE,
                "Проверка через SimpleDateFormat допускает нормализацию неверных дат",
                ErrorLevel.MAJOR, ErrorType.DATE_AND_TIME, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CalendarValidation.legacy(scan);
    }
}

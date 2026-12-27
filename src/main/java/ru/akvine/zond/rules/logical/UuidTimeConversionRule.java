package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.identifiers.UuidChecks;

@Component
public class UuidTimeConversionRule extends EnterpriseRule {
    public UuidTimeConversionRule() {
        super(RuleCodes.UUID_TIME_CONVERSION_RULE_CODE,
                "Проверяет единицы времени и расположение временной метки при переводе UUID в Instant",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        UuidChecks.inspect(scan, UuidChecks.Kind.CONVERSION);
    }
}

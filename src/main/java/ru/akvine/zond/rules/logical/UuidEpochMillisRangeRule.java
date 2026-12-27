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
public class UuidEpochMillisRangeRule extends EnterpriseRule {
    public UuidEpochMillisRangeRule() {
        super(RuleCodes.UUID_EPOCH_MILLIS_RANGE_RULE_CODE,
                "Проверяет 48-битный диапазон времени в UUID.ofEpochMillis",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        UuidChecks.inspect(scan, UuidChecks.Kind.RANGE);
    }
}

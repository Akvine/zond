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
public class UuidEpochMillisUnitRule extends EnterpriseRule {
    public UuidEpochMillisUnitRule() {
        super(RuleCodes.UUID_EPOCH_MILLIS_UNIT_RULE_CODE,
                "Находит передачу секунд или наносекунд вместо миллисекунд в UUID.ofEpochMillis",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        UuidChecks.inspect(scan, UuidChecks.Kind.UNIT);
    }
}

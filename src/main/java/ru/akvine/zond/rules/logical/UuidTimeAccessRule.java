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
public class UuidTimeAccessRule extends EnterpriseRule {
    public UuidTimeAccessRule() {
        super(RuleCodes.UUID_TIME_ACCESS_RULE_CODE,
                "Находит вызов timestamp, clockSequence или node для UUID с версией, отличной от 1",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        UuidChecks.inspect(scan, UuidChecks.Kind.ACCESS);
    }
}

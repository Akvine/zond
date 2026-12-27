package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.testing.JUnitChecks;

@Component
public class JUnitNullPrimitiveSourceRule extends EnterpriseRule {
    public JUnitNullPrimitiveSourceRule() {
        super(RuleCodes.J_UNIT_NULL_PRIMITIVE_SOURCE_RULE_CODE,
                "Ищет передачу null из @NullSource в примитивный параметр",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public void inspect(Review scan) {
        JUnitChecks.inspect(scan, JUnitChecks.Kind.NULL_VALUE);
    }
}

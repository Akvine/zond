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
public class JUnitEmptySourceTypeRule extends EnterpriseRule {
    public JUnitEmptySourceTypeRule() {
        super(RuleCodes.J_UNIT_EMPTY_SOURCE_TYPE_RULE_CODE,
                "Проверяет совместимость пустого значения с типом параметра и версией Jupiter",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public void inspect(Review scan) {
        JUnitChecks.inspect(scan, JUnitChecks.Kind.EMPTY_VALUE);
    }
}

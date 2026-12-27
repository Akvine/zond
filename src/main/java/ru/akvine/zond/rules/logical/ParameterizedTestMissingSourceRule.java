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
public class ParameterizedTestMissingSourceRule extends EnterpriseRule {
    public ParameterizedTestMissingSourceRule() {
        super(RuleCodes.PARAMETERIZED_TEST_MISSING_SOURCE_RULE_CODE,
                "Ищет параметризованные тесты без поставщика аргументов",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public void inspect(Review scan) {
        JUnitChecks.inspect(scan, JUnitChecks.Kind.SOURCE);
    }
}

package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.testing.MockitoChecks;

@Component
public class UnboxingMockitoMatcherRule extends EnterpriseRule {
    public UnboxingMockitoMatcherRule() {
        super(RuleCodes.UNBOXING_MOCKITO_MATCHER_RULE_CODE,
                "Проверяет распаковку null из сопоставителя Mockito в примитивный параметр",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public void inspect(Review scan) {
        MockitoChecks.inspect(scan, MockitoChecks.Kind.UNBOX);
    }
}

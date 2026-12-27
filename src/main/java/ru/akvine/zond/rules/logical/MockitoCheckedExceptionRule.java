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
public class MockitoCheckedExceptionRule extends EnterpriseRule {
    public MockitoCheckedExceptionRule() {
        super(RuleCodes.MOCKITO_CHECKED_EXCEPTION_RULE_CODE,
                "Ищет недопустимое проверяемое исключение в ответе Mockito",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public void inspect(Review scan) {
        MockitoChecks.inspect(scan, MockitoChecks.Kind.EXCEPTION);
    }
}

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
public class UnfinishedMockitoStubbingRule extends EnterpriseRule {
    public UnfinishedMockitoStubbingRule() {
        super(RuleCodes.UNFINISHED_MOCKITO_STUBBING_RULE_CODE,
                "Находит незавершённую настройку Mockito без ответа",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public void inspect(Review scan) {
        MockitoChecks.inspect(scan, MockitoChecks.Kind.UNFINISHED);
    }
}

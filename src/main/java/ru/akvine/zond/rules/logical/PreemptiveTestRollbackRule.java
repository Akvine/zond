package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.testing.TestRollbackChecks;

@Component
public class PreemptiveTestRollbackRule extends EnterpriseRule {
    public PreemptiveTestRollbackRule() {
        super(RuleCodes.PREEMPTIVE_TEST_ROLLBACK_RULE_CODE,
                "Ищет запись в БД в отдельном потоке assertTimeoutPreemptively при откате теста",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public void inspect(Review scan) {
        TestRollbackChecks.inspect(scan, TestRollbackChecks.Kind.PREEMPTIVE);
    }
}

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
public class ServerTestRollbackRule extends EnterpriseRule {
    public ServerTestRollbackRule() {
        super(RuleCodes.SERVER_TEST_ROLLBACK_RULE_CODE,
                "Предупреждает о границе отката при изменяющем HTTP-запросе к серверу Spring Boot",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public void inspect(Review scan) {
        TestRollbackChecks.inspect(scan, TestRollbackChecks.Kind.SERVER);
    }
}

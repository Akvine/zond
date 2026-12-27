package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.testing.TestContainerChecks;

@Component
public class InvalidContainerTypeRule extends EnterpriseRule {
    public InvalidContainerTypeRule() {
        super(RuleCodes.INVALID_CONTAINER_TYPE_RULE_CODE,
                "Проверяет совместимость объявленного типа @Container с Testcontainers Startable",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public void inspect(Review scan) {
        TestContainerChecks.inspect(scan, TestContainerChecks.Kind.TYPE);
    }
}

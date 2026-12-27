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
public class EarlyContainerPortRule extends EnterpriseRule {
    public EarlyContainerPortRule() {
        super(RuleCodes.EARLY_CONTAINER_PORT_RULE_CODE,
                "Находит чтение назначенного порта до запуска контейнера расширением JUnit",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public void inspect(Review scan) {
        TestContainerChecks.inspect(scan, TestContainerChecks.Kind.PORT);
    }
}

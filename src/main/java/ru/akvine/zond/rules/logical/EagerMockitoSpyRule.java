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
public class EagerMockitoSpyRule extends EnterpriseRule {
    public EagerMockitoSpyRule() {
        super(RuleCodes.EAGER_MOCKITO_SPY_RULE_CODE,
                "Ищет реальный вызов при настройке ответа Mockito spy через when или given",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public void inspect(Review scan) {
        MockitoChecks.inspect(scan, MockitoChecks.Kind.SPY);
    }
}

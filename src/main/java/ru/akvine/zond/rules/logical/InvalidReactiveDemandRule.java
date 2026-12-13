package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ProtocolFlow;
import ru.akvine.zond.rules.support.Review;

@Component
public class InvalidReactiveDemandRule extends EnterpriseRule {
    public InvalidReactiveDemandRule() {
        super(RuleCodes.INVALID_REACTIVE_DEMAND_RULE_CODE,
                "Некорректный запрос элементов через Subscription",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        ProtocolFlow.inspect(scan, ProtocolFlow.Kind.INVALID_REACTIVE_DEMAND);
    }
}

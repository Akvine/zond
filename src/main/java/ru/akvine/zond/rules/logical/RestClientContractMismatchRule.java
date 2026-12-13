package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ServiceBoundaries;
import ru.akvine.zond.rules.support.Review;

@Component
public class RestClientContractMismatchRule extends EnterpriseRule {
    public RestClientContractMismatchRule() {
        super(RuleCodes.REST_CLIENT_CONTRACT_MISMATCH_RULE_CODE,
                "Контракт HTTP-клиента расходится с объявлением обработчика",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        ServiceBoundaries.inspect(scan, ServiceBoundaries.Kind.REST_CLIENT_CONTRACT_MISMATCH);
    }
}

package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.web.ResponseContracts;

@Component
public class ConflictingResponseStatusRule extends EnterpriseRule {
    public ConflictingResponseStatusRule() {
        super(RuleCodes.CONFLICTING_RESPONSE_STATUS_RULE_CODE,
                "Код в @ResponseStatus расходится с фактическим статусом ResponseEntity",
                ErrorLevel.MINOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ResponseContracts.inspect(scan, ResponseContracts.Kind.CONFLICT);
    }
}

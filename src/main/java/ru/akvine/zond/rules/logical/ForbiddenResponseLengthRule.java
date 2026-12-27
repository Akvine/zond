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
public class ForbiddenResponseLengthRule extends EnterpriseRule {
    public ForbiddenResponseLengthRule() {
        super(RuleCodes.FORBIDDEN_RESPONSE_LENGTH_RULE_CODE,
                "В ответе со статусом 1xx или 204 установлен Content-Length",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ResponseContracts.inspect(scan, ResponseContracts.Kind.FORBIDDEN_LENGTH);
    }
}

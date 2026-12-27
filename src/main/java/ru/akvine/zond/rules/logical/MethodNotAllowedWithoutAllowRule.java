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
public class MethodNotAllowedWithoutAllowRule extends EnterpriseRule {
    public MethodNotAllowedWithoutAllowRule() {
        super(RuleCodes.METHOD_NOT_ALLOWED_WITHOUT_ALLOW_RULE_CODE,
                "В ответе 405 не указан заголовок Allow",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ResponseContracts.inspect(scan, ResponseContracts.Kind.ALLOW);
    }
}

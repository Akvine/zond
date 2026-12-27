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
public class ForbiddenResponseBodyRule extends EnterpriseRule {
    public ForbiddenResponseBodyRule() {
        super(RuleCodes.FORBIDDEN_RESPONSE_BODY_RULE_CODE,
                "Тело ответа при статусе, который не допускает содержимое",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ResponseContracts.inspect(scan, ResponseContracts.Kind.NO_BODY);
    }
}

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
public class SuccessfulExceptionResponseRule extends EnterpriseRule {
    public SuccessfulExceptionResponseRule() {
        super(RuleCodes.SUCCESSFUL_EXCEPTION_RESPONSE_RULE_CODE,
                "REST-обработчик исключения возвращает успешный HTTP-статус",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ResponseContracts.inspect(scan, ResponseContracts.Kind.SUCCESS_ERROR);
    }
}

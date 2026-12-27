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
public class WrongProtocolErrorStatusRule extends EnterpriseRule {
    public WrongProtocolErrorStatusRule() {
        super(RuleCodes.WRONG_PROTOCOL_ERROR_STATUS_RULE_CODE,
                "Ошибка HTTP-метода или формата представления возвращает несоответствующий статус",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ResponseContracts.inspect(scan, ResponseContracts.Kind.PROTOCOL);
    }
}

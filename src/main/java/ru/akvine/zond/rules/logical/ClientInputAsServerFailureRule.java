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
public class ClientInputAsServerFailureRule extends EnterpriseRule {
    public ClientInputAsServerFailureRule() {
        super(RuleCodes.CLIENT_INPUT_AS_SERVER_FAILURE_RULE_CODE,
                "Ошибка разбора запроса или проверки его параметров превращается в 5xx",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ResponseContracts.inspect(scan, ResponseContracts.Kind.INPUT);
    }
}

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
public class InvalidHttpStatusRule extends EnterpriseRule {
    public InvalidHttpStatusRule() {
        super(RuleCodes.INVALID_HTTP_STATUS_RULE_CODE,
                "Код ответа вне допустимого для HTTP диапазона от 100 до 599",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.CONFIRMED);
    }

    @Override
    public void inspect(Review scan) {
        ResponseContracts.inspect(scan, ResponseContracts.Kind.STATUS_RANGE);
    }
}

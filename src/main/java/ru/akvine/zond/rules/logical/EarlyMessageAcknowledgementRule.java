package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.EnterpriseAnalysis;
import ru.akvine.zond.rules.support.Review;

@Component
public class EarlyMessageAcknowledgementRule extends EnterpriseRule {
    public EarlyMessageAcknowledgementRule() {
        super(RuleCodes.EARLY_MESSAGE_ACKNOWLEDGEMENT_RULE_CODE,
                "Подтверждение сообщения до завершения записи",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        EnterpriseAnalysis.inspect(scan, EnterpriseAnalysis.Kind.EARLY_MESSAGE_ACKNOWLEDGEMENT);
    }
}

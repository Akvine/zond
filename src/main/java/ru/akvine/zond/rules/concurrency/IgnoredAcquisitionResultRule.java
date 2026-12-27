package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.concurrent.GateProtocols;

@Component
public class IgnoredAcquisitionResultRule extends EnterpriseRule {
    public IgnoredAcquisitionResultRule() {
        super(RuleCodes.IGNORED_ACQUISITION_RESULT_RULE_CODE,
                "Результат попытки захвата не проверяется перед освобождением",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        GateProtocols.uncheckedAcquisition(scan);
    }
}

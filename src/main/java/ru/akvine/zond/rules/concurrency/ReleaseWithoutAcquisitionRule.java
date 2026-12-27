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
public class ReleaseWithoutAcquisitionRule extends EnterpriseRule {
    public ReleaseWithoutAcquisitionRule() {
        super(RuleCodes.RELEASE_WITHOUT_ACQUISITION_RULE_CODE,
                "Ресурс освобождается в finally даже при неудачном захвате",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        GateProtocols.releaseAfterFailure(scan);
    }
}

package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.metrics.MicrometerAnalysis;

@Component
public class ReboundGaugeStateRule extends EnterpriseRule {
    public ReboundGaugeStateRule() {
        super(RuleCodes.REBOUND_GAUGE_STATE_RULE_CODE,
                "Повторная регистрация Gauge с прежним идентификатором не заменяет объект наблюдения",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        MicrometerAnalysis.inspect(scan, MicrometerAnalysis.Kind.DUPLICATE_GAUGE);
    }
}

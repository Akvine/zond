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
public class DecreasingMicrometerCounterRule extends EnterpriseRule {
    public DecreasingMicrometerCounterRule() {
        super(RuleCodes.DECREASING_MICROMETER_COUNTER_RULE_CODE,
                "Счётчик Micrometer увеличивается на отрицательную величину",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        MicrometerAnalysis.inspect(scan, MicrometerAnalysis.Kind.DECREASE);
    }
}

package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.metrics.MicrometerAnalysis;

@Component
public class UnboundedMetricNameRule extends EnterpriseRule {
    public UnboundedMetricNameRule() {
        super(RuleCodes.UNBOUNDED_METRIC_NAME_RULE_CODE,
                "В имя метрики Micrometer включён идентификатор или другое неограниченное значение",
                ErrorLevel.MAJOR, ErrorType.PERFORMANCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        MicrometerAnalysis.inspect(scan, MicrometerAnalysis.Kind.NAME);
    }
}

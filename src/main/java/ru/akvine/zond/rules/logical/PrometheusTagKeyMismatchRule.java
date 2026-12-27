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
public class PrometheusTagKeyMismatchRule extends EnterpriseRule {
    public PrometheusTagKeyMismatchRule() {
        super(RuleCodes.PROMETHEUS_TAG_KEY_MISMATCH_RULE_CODE,
                "В реестре Prometheus один вид метрики с одним именем получает разные наборы ключей меток",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        MicrometerAnalysis.inspect(scan, MicrometerAnalysis.Kind.KEYS);
    }
}

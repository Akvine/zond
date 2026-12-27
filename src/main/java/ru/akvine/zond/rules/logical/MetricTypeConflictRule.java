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
public class MetricTypeConflictRule extends EnterpriseRule {
    public MetricTypeConflictRule() {
        super(RuleCodes.METRIC_TYPE_CONFLICT_RULE_CODE,
                "Для одного идентификатора в реестре Micrometer указаны разные типы метрик",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        MicrometerAnalysis.inspect(scan, MicrometerAnalysis.Kind.COLLISION);
    }
}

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
public class DiscardedMetricTagsRule extends EnterpriseRule {
    public DiscardedMetricTagsRule() {
        super(RuleCodes.DISCARDED_METRIC_TAGS_RULE_CODE,
                "Результат объединения неизменяемых меток Micrometer не используется",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        MicrometerAnalysis.inspect(scan, MicrometerAnalysis.Kind.LOST_TAG);
    }
}

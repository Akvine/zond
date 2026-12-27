package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.routes.ApiVersionAnalysis;

@Component
public class InvalidApiVersionSegmentRule extends EnterpriseRule {
    public InvalidApiVersionSegmentRule() {
        super(RuleCodes.INVALID_API_VERSION_SEGMENT_RULE_CODE,
                "Выбранный сегмент пути не позволяет получить ожидаемую версию API",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ApiVersionAnalysis.inspect(scan, ApiVersionAnalysis.Kind.SEGMENT);
    }
}

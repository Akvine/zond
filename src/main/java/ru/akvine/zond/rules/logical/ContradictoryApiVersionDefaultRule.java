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
public class ContradictoryApiVersionDefaultRule extends EnterpriseRule {
    public ContradictoryApiVersionDefaultRule() {
        super(RuleCodes.CONTRADICTORY_API_VERSION_DEFAULT_RULE_CODE,
                "Версия API одновременно обязательна и имеет значение по умолчанию",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ApiVersionAnalysis.inspect(scan, ApiVersionAnalysis.Kind.REQUIRED);
    }
}

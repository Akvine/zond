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
public class MissingApiVersionResolverRule extends EnterpriseRule {
    public MissingApiVersionResolverRule() {
        super(RuleCodes.MISSING_API_VERSION_RESOLVER_RULE_CODE,
                "Маршрутизация по версии API настроена без видимого источника версии",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ApiVersionAnalysis.inspect(scan, ApiVersionAnalysis.Kind.RESOLVER);
    }
}

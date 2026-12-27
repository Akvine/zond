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
public class InvalidApiVersionRule extends EnterpriseRule {
    public InvalidApiVersionRule() {
        super(RuleCodes.INVALID_API_VERSION_RULE_CODE,
                "Стандартный разборщик Spring не принимает заданную версию API",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ApiVersionAnalysis.inspect(scan, ApiVersionAnalysis.Kind.FORMAT);
    }
}

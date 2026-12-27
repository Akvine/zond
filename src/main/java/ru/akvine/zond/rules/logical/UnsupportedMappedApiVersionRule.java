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
public class UnsupportedMappedApiVersionRule extends EnterpriseRule {
    public UnsupportedMappedApiVersionRule() {
        super(RuleCodes.UNSUPPORTED_MAPPED_API_VERSION_RULE_CODE,
                "Ни одна из разрешённых версий API не подходит обработчику",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ApiVersionAnalysis.inspect(scan, ApiVersionAnalysis.Kind.SUPPORTED);
    }
}

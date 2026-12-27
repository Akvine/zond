package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.openapi.OpenApiCompatibility;

@Component
public class WidenedOpenApiResponseRule extends EnterpriseRule {
    public WidenedOpenApiResponseRule() {
        super(RuleCodes.WIDENED_OPEN_API_RESPONSE_RULE_CODE,
                "Схема ответа допускает значения вне прежнего контракта",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        OpenApiCompatibility.inspect(scan, OpenApiCompatibility.Kind.RESPONSE);
    }
}

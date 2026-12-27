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
public class NewRequiredOpenApiFieldRule extends EnterpriseRule {
    public NewRequiredOpenApiFieldRule() {
        super(RuleCodes.NEW_REQUIRED_OPEN_API_FIELD_RULE_CODE,
                "В схеме запроса появилось обязательное поле",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        OpenApiCompatibility.inspect(scan, OpenApiCompatibility.Kind.FIELD);
    }
}

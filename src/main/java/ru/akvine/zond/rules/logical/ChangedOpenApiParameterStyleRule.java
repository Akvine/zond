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
public class ChangedOpenApiParameterStyleRule extends EnterpriseRule {
    public ChangedOpenApiParameterStyleRule() {
        super(RuleCodes.CHANGED_OPEN_API_PARAMETER_STYLE_RULE_CODE,
                "Изменена сериализация параметра HTTP в OpenAPI",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        OpenApiCompatibility.inspect(scan, OpenApiCompatibility.Kind.STYLE);
    }
}

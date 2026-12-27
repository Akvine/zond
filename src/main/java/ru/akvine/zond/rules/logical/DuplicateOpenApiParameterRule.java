package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.openapi.OpenApiChecks;

@Component
public class DuplicateOpenApiParameterRule extends EnterpriseRule {
    public DuplicateOpenApiParameterRule() {
        super(RuleCodes.DUPLICATE_OPEN_API_PARAMETER_RULE_CODE,
                "Параметр OpenAPI объявлен дважды в одном списке",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        OpenApiChecks.inspect(scan, OpenApiChecks.Kind.PARAMETER);
    }
}

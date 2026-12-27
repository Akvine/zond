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
public class EquivalentOpenApiPathsRule extends EnterpriseRule {
    public EquivalentOpenApiPathsRule() {
        super(RuleCodes.EQUIVALENT_OPEN_API_PATHS_RULE_CODE,
                "Пути OpenAPI различаются только именами переменных",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        OpenApiChecks.inspect(scan, OpenApiChecks.Kind.SHAPE);
    }
}

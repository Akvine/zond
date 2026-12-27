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
public class DuplicateOpenApiKeyRule extends EnterpriseRule {
    public DuplicateOpenApiKeyRule() {
        super(RuleCodes.DUPLICATE_OPEN_API_KEY_RULE_CODE,
                "Повторный ключ объекта в спецификации OpenAPI",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        OpenApiChecks.inspect(scan, OpenApiChecks.Kind.DUPLICATE);
    }
}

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
public class RequiredOpenApiInputRule extends EnterpriseRule {
    public RequiredOpenApiInputRule() {
        super(RuleCodes.REQUIRED_OPEN_API_INPUT_RULE_CODE,
                "Операция требует ранее необязательный ввод",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        OpenApiCompatibility.inspect(scan, OpenApiCompatibility.Kind.INPUT);
    }
}

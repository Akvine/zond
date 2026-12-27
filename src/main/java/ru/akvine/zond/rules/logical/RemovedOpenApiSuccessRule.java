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
public class RemovedOpenApiSuccessRule extends EnterpriseRule {
    public RemovedOpenApiSuccessRule() {
        super(RuleCodes.REMOVED_OPEN_API_SUCCESS_RULE_CODE,
                "Из спецификации исчез успешный ответ или тип содержимого",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        OpenApiCompatibility.inspect(scan, OpenApiCompatibility.Kind.SUCCESS);
    }
}

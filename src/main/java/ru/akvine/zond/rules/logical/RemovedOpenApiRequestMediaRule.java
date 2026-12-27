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
public class RemovedOpenApiRequestMediaRule extends EnterpriseRule {
    public RemovedOpenApiRequestMediaRule() {
        super(RuleCodes.REMOVED_OPEN_API_REQUEST_MEDIA_RULE_CODE,
                "Из контракта исчез допустимый тип содержимого запроса",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        OpenApiCompatibility.inspect(scan, OpenApiCompatibility.Kind.MEDIA);
    }
}

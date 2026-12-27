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
public class UnresolvedOpenApiReferenceRule extends EnterpriseRule {
    public UnresolvedOpenApiReferenceRule() {
        super(RuleCodes.UNRESOLVED_OPEN_API_REFERENCE_RULE_CODE,
                "Локальная ссылка OpenAPI указывает за пределы документа или на отсутствующий элемент",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        OpenApiChecks.inspect(scan, OpenApiChecks.Kind.REFERENCE);
    }
}

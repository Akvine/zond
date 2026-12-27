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
public class IncompleteOpenApiDocumentRule extends EnterpriseRule {
    public IncompleteOpenApiDocumentRule() {
        super(RuleCodes.INCOMPLETE_OPEN_API_DOCUMENT_RULE_CODE,
                "В документе OpenAPI отсутствуют обязательные сведения о контракте",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        OpenApiChecks.inspect(scan, OpenApiChecks.Kind.ROOT);
    }
}

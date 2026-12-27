package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.routes.RouteDeclarations;

@Component
public class InvalidSpringRoutePatternRule extends EnterpriseRule {
    public InvalidSpringRoutePatternRule() {
        super(RuleCodes.INVALID_SPRING_ROUTE_PATTERN_RULE_CODE,
                "В адресе обработчика Spring недопустимый шаблон PathPattern",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        RouteDeclarations.patterns(scan);
    }
}

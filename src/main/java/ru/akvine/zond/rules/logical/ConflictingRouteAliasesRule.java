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
public class ConflictingRouteAliasesRule extends EnterpriseRule {
    public ConflictingRouteAliasesRule() {
        super(RuleCodes.CONFLICTING_ROUTE_ALIASES_RULE_CODE,
                "В аннотации Spring заданы разные значения взаимозаменяемых атрибутов",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.CONFIRMED);
    }

    @Override
    public void inspect(Review scan) {
        RouteDeclarations.aliases(scan);
    }
}

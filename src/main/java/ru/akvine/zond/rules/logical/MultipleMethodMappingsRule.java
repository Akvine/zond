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
public class MultipleMethodMappingsRule extends EnterpriseRule {
    public MultipleMethodMappingsRule() {
        super(RuleCodes.MULTIPLE_METHOD_MAPPINGS_RULE_CODE,
                "У метода несколько аннотаций маршрутизации Spring MVC",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        RouteDeclarations.multiple(scan);
    }
}

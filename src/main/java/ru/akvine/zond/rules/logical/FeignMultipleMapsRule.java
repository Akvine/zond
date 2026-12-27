package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.routes.FeignDeclarations;

@Component
public class FeignMultipleMapsRule extends EnterpriseRule {
    public FeignMultipleMapsRule() {
        super(RuleCodes.FEIGN_MULTIPLE_MAPS_RULE_CODE,
                "У метода Feign несколько карт заголовков или несколько карт параметров запроса",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        FeignDeclarations.inspect(scan, FeignDeclarations.Kind.MAPS);
    }
}

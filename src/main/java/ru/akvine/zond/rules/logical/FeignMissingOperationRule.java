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
public class FeignMissingOperationRule extends EnterpriseRule {
    public FeignMissingOperationRule() {
        super(RuleCodes.FEIGN_MISSING_OPERATION_RULE_CODE,
                "У абстрактного метода Feign отсутствует HTTP-маршрут",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        FeignDeclarations.inspect(scan, FeignDeclarations.Kind.MISSING);
    }
}

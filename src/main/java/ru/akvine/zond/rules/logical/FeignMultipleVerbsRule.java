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
public class FeignMultipleVerbsRule extends EnterpriseRule {
    public FeignMultipleVerbsRule() {
        super(RuleCodes.FEIGN_MULTIPLE_VERBS_RULE_CODE,
                "Операция Feign объявляет несколько HTTP-методов",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        FeignDeclarations.inspect(scan, FeignDeclarations.Kind.METHODS);
    }
}

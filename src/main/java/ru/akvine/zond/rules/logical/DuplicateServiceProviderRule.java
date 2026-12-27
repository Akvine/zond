package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.jpms.ModuleChecks;

@Component
public class DuplicateServiceProviderRule extends EnterpriseRule {
    public DuplicateServiceProviderRule() {
        super(RuleCodes.DUPLICATE_SERVICE_PROVIDER_RULE_CODE,
                "Выявляет повторные provides для сервиса и дубли реализаций внутри with",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.CONFIRMED);
    }

    @Override
    public void inspect(Review scan) {
        ModuleChecks.inspect(scan, ModuleChecks.Kind.PROVIDES);
    }
}

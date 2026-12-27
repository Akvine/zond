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
public class NonInstantiableProviderRule extends EnterpriseRule {
    public NonInstantiableProviderRule() {
        super(RuleCodes.NON_INSTANTIABLE_PROVIDER_RULE_CODE,
                "Ищет абстрактного или нестатического внутреннего провайдера без подходящей фабрики",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ModuleChecks.inspect(scan, ModuleChecks.Kind.INSTANTIATION);
    }
}

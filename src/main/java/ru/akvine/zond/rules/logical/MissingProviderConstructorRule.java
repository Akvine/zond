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
public class MissingProviderConstructorRule extends EnterpriseRule {
    public MissingProviderConstructorRule() {
        super(RuleCodes.MISSING_PROVIDER_CONSTRUCTOR_RULE_CODE,
                "Проверяет публичный конструктор провайдера без аргументов при отсутствии фабрики",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ModuleChecks.inspect(scan, ModuleChecks.Kind.CONSTRUCTOR);
    }
}

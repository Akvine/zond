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
public class IllegalBaseModuleModifierRule extends EnterpriseRule {
    public IllegalBaseModuleModifierRule() {
        super(RuleCodes.ILLEGAL_BASE_MODULE_MODIFIER_RULE_CODE,
                "Проверяет допустимость модификаторов requires java.base для целевой Java",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.CONFIRMED);
    }

    @Override
    public void inspect(Review scan) {
        ModuleChecks.inspect(scan, ModuleChecks.Kind.BASE);
    }
}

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
public class DuplicateModuleRequirementRule extends EnterpriseRule {
    public DuplicateModuleRequirementRule() {
        super(RuleCodes.DUPLICATE_MODULE_REQUIREMENT_RULE_CODE,
                "Находит повторный requires одного модуля",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.CONFIRMED);
    }

    @Override
    public void inspect(Review scan) {
        ModuleChecks.inspect(scan, ModuleChecks.Kind.REQUIREMENT);
    }
}

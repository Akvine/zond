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
public class ForeignModuleServiceUseRule extends EnterpriseRule {
    public ForeignModuleServiceUseRule() {
        super(RuleCodes.FOREIGN_MODULE_SERVICE_USE_RULE_CODE,
                "Выявляет вызов Module.addUses для чужого именованного модуля",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ModuleChecks.inspect(scan, ModuleChecks.Kind.FOREIGN_USES);
    }
}

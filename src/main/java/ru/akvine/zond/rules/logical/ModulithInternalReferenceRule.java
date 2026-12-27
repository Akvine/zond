package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.modulith.ModulithAnalysis;

@Component
public class ModulithInternalReferenceRule extends EnterpriseRule {
    public ModulithInternalReferenceRule() {
        super(RuleCodes.MODULITH_INTERNAL_REFERENCE_RULE_CODE,
                "Модуль Spring Modulith обращается к закрытому типу другого модуля",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ModulithAnalysis.inspect(scan, ModulithAnalysis.Kind.INTERNAL);
    }
}

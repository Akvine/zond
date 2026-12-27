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
public class ModulithNestedReferenceRule extends EnterpriseRule {
    public ModulithNestedReferenceRule() {
        super(RuleCodes.MODULITH_NESTED_REFERENCE_RULE_CODE,
                "Внешний модуль обращается к вложенному модулю Spring Modulith напрямую",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ModulithAnalysis.inspect(scan, ModulithAnalysis.Kind.NESTED);
    }
}

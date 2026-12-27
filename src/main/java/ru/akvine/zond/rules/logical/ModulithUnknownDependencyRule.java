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
public class ModulithUnknownDependencyRule extends EnterpriseRule {
    public ModulithUnknownDependencyRule() {
        super(RuleCodes.MODULITH_UNKNOWN_DEPENDENCY_RULE_CODE,
                "В allowedDependencies указано неизвестное имя модуля или интерфейса",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ModulithAnalysis.inspect(scan, ModulithAnalysis.Kind.UNKNOWN);
    }
}

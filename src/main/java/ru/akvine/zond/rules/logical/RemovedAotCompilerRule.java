package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.AotCompiler;

@Component
public class RemovedAotCompilerRule extends EnterpriseRule {
    public RemovedAotCompilerRule() {
        super(RuleCodes.REMOVED_AOT_COMPILER_RULE_CODE,
                "Выявляет вызов jaotc в этапе сборки Docker с JDK 17 или новее",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        AotCompiler.inspect(scan);
    }
}

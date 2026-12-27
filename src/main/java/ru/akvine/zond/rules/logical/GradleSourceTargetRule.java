package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.build.CompilerChecks;

@Component
public class GradleSourceTargetRule extends EnterpriseRule {
    public GradleSourceTargetRule() {
        super(RuleCodes.GRADLE_SOURCE_TARGET_RULE_CODE,
                "Ищет sourceCompatibility выше targetCompatibility без переопределения через release",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CompilerChecks.inspect(scan, CompilerChecks.Kind.SOURCE);
    }
}

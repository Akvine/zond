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
public class GradleToolchainReleaseRule extends EnterpriseRule {
    public GradleToolchainReleaseRule() {
        super(RuleCodes.GRADLE_TOOLCHAIN_RELEASE_RULE_CODE,
                "Проверяет, поддерживает ли JDK из Gradle toolchain запрошенную версию Java",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CompilerChecks.inspect(scan, CompilerChecks.Kind.TOOLCHAIN);
    }
}

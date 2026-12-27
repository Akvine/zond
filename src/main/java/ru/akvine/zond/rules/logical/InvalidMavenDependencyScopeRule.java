package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.build.MavenChecks;

@Component
public class InvalidMavenDependencyScopeRule extends EnterpriseRule {
    public InvalidMavenDependencyScopeRule() {
        super(RuleCodes.INVALID_MAVEN_DEPENDENCY_SCOPE_RULE_CODE,
                "Область действия зависимости не поддерживается в этом разделе Maven",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        MavenChecks.inspect(scan, MavenChecks.Kind.SCOPE);
    }
}

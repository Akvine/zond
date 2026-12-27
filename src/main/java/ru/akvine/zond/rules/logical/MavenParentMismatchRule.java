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
public class MavenParentMismatchRule extends EnterpriseRule {
    public MavenParentMismatchRule() {
        super(RuleCodes.MAVEN_PARENT_MISMATCH_RULE_CODE,
                "Локальный родитель по relativePath не соответствует координатам parent",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        MavenChecks.inspect(scan, MavenChecks.Kind.PARENT);
    }
}

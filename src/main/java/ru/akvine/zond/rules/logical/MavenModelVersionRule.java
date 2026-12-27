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
public class MavenModelVersionRule extends EnterpriseRule {
    public MavenModelVersionRule() {
        super(RuleCodes.MAVEN_MODEL_VERSION_RULE_CODE,
                "Версия модели POM отсутствует или некорректна",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        MavenChecks.inspect(scan, MavenChecks.Kind.MODEL);
    }
}

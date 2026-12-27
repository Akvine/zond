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
public class InvalidMavenRepositoryRule extends EnterpriseRule {
    public InvalidMavenRepositoryRule() {
        super(RuleCodes.INVALID_MAVEN_REPOSITORY_RULE_CODE,
                "Объявление репозитория Maven не имеет корректного идентификатора или URL",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        MavenChecks.inspect(scan, MavenChecks.Kind.REPOSITORY);
    }
}

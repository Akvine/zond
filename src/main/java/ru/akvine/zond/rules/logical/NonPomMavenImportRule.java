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
public class NonPomMavenImportRule extends EnterpriseRule {
    public NonPomMavenImportRule() {
        super(RuleCodes.NON_POM_MAVEN_IMPORT_RULE_CODE,
                "Для импорта dependencyManagement требуется зависимость типа pom",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        MavenChecks.inspect(scan, MavenChecks.Kind.IMPORT);
    }
}

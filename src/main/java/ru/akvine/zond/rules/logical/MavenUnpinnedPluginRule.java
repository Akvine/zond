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
public class MavenUnpinnedPluginRule extends EnterpriseRule {
    public MavenUnpinnedPluginRule() {
        super(RuleCodes.MAVEN_UNPINNED_PLUGIN_RULE_CODE,
                "Версия стороннего плагина не зафиксирована в автономном POM",
                ErrorLevel.MINOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        MavenChecks.inspect(scan, MavenChecks.Kind.UNPINNED);
    }
}

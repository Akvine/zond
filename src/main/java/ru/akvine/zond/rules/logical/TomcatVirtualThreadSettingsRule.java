package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.binding.TomcatSettings;

@Component
public class TomcatVirtualThreadSettingsRule extends EnterpriseRule {
    public TomcatVirtualThreadSettingsRule() {
        super(RuleCodes.TOMCAT_VIRTUAL_THREAD_SETTINGS_RULE_CODE,
                "Настройки пула Tomcat не действуют с виртуальными потоками",
                ErrorLevel.MINOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        TomcatSettings.inspect(scan, TomcatSettings.Kind.VIRTUAL);
    }
}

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
public class TomcatSubmillisecondTimeoutRule extends EnterpriseRule {
    public TomcatSubmillisecondTimeoutRule() {
        super(RuleCodes.TOMCAT_SUBMILLISECOND_TIMEOUT_RULE_CODE,
                "Ненулевой таймаут Tomcat округляется до нуля миллисекунд",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        TomcatSettings.inspect(scan, TomcatSettings.Kind.PRECISION);
    }
}

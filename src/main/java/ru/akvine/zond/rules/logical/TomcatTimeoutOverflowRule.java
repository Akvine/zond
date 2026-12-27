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
public class TomcatTimeoutOverflowRule extends EnterpriseRule {
    public TomcatTimeoutOverflowRule() {
        super(RuleCodes.TOMCAT_TIMEOUT_OVERFLOW_RULE_CODE,
                "Таймаут Tomcat не помещается в целое число миллисекунд",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        TomcatSettings.inspect(scan, TomcatSettings.Kind.TIMEOUT);
    }
}

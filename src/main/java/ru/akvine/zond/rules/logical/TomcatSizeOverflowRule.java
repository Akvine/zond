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
public class TomcatSizeOverflowRule extends EnterpriseRule {
    public TomcatSizeOverflowRule() {
        super(RuleCodes.TOMCAT_SIZE_OVERFLOW_RULE_CODE,
                "Размер в байтах не помещается в параметр коннектора Tomcat",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        TomcatSettings.inspect(scan, TomcatSettings.Kind.SIZE);
    }
}

package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.memory.ReferenceReads;

@Component
public class RepeatedWeakReferenceReadRule extends EnterpriseRule {
    public RepeatedWeakReferenceReadRule() {
        super(RuleCodes.REPEATED_WEAK_REFERENCE_READ_RULE_CODE,
                "Разыменование повторного результата Reference.get() после проверки предыдущего",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ReferenceReads.inspect(scan);
    }
}

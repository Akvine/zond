package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.hibernate.ManagedWrites;

@Component
public class DetachedChangeBeforeFlushRule extends EnterpriseRule {
    public DetachedChangeBeforeFlushRule() {
        super(RuleCodes.DETACHED_CHANGE_BEFORE_FLUSH_RULE_CODE,
                "После отсоединения сущность изменяется перед flush",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ManagedWrites.detached(scan);
    }
}

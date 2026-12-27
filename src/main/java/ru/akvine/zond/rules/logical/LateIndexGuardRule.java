package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.text.LateIndexGuard;

@Component
public class LateIndexGuardRule extends EnterpriseRule {
    public LateIndexGuardRule() {
        super(RuleCodes.LATE_INDEX_GUARD_RULE_CODE,
                "Доступ по индексу в условии выполняется раньше проверки границы",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        LateIndexGuard.inspect(scan);
    }
}

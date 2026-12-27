package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.memory.WeakOwners;

@Component
public class CleanerCapturesReferentRule extends EnterpriseRule {
    public CleanerCapturesReferentRule() {
        super(RuleCodes.CLEANER_CAPTURES_REFERENT_RULE_CODE,
                "Обработчик Cleaner удерживает объект, который требуется освободить",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        WeakOwners.cleaners(scan);
    }
}

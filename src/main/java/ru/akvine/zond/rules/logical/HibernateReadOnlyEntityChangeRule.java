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
public class HibernateReadOnlyEntityChangeRule extends EnterpriseRule {
    public HibernateReadOnlyEntityChangeRule() {
        super(RuleCodes.HIBERNATE_READ_ONLY_ENTITY_CHANGE_RULE_CODE,
                "Режим чтения в сессии мешает сохранению изменения",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ManagedWrites.readOnly(scan);
    }
}

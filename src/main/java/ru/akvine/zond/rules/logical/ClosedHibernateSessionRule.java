package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.PersistenceFlow;
import ru.akvine.zond.rules.support.Review;

@Component
public class ClosedHibernateSessionRule extends EnterpriseRule {
    public ClosedHibernateSessionRule() {
        super(RuleCodes.CLOSED_HIBERNATE_SESSION_RULE_CODE,
                "Использование закрытой сессии или неинициализированной связи",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        PersistenceFlow.inspect(scan, PersistenceFlow.Kind.SESSION);
    }
}

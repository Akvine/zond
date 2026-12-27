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
public class EntityManagerClearBeforeFlushRule extends EnterpriseRule {
    public EntityManagerClearBeforeFlushRule() {
        super(RuleCodes.ENTITY_MANAGER_CLEAR_BEFORE_FLUSH_RULE_CODE,
                "Очистка persistence context при наличии неотправленных изменений",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        PersistenceFlow.inspect(scan, PersistenceFlow.Kind.CLEAR_BEFORE_FLUSH);
    }
}

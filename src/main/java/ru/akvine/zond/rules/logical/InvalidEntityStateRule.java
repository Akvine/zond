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
public class InvalidEntityStateRule extends EnterpriseRule {
    public InvalidEntityStateRule() {
        super(RuleCodes.INVALID_ENTITY_STATE_RULE_CODE,
                "Операция JPA несовместима с текущим состоянием сущности",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        PersistenceFlow.inspect(scan, PersistenceFlow.Kind.ENTITY);
    }
}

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
public class ImmutableEntityWriteRule extends EnterpriseRule {
    public ImmutableEntityWriteRule() {
        super(RuleCodes.IMMUTABLE_ENTITY_WRITE_RULE_CODE,
                "Изменение @Immutable не сохраняется при синхронизации Hibernate",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ManagedWrites.immutable(scan);
    }
}

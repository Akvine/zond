package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.PersistenceFacts;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class EntityManagerClearBeforeFlushRule extends EnterpriseRule {
    public EntityManagerClearBeforeFlushRule() {
        super(RuleCodes.ENTITY_MANAGER_CLEAR_BEFORE_FLUSH_RULE_CODE,
                "Очистка persistence context при наличии неотправленных изменений",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("clear").filter(Evidence::entityManager)
                .filter(c -> method(c).filter(m -> PersistenceFacts.unflushed(c, m)).isPresent())
                .forEach(c -> scan.report(c, "Проверьте, нужно ли вызвать flush() перед clear"));
    }
}

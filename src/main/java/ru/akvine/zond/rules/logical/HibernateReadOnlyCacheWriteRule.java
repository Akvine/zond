package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.hibernate.HibernateCaches;

@Component
public class HibernateReadOnlyCacheWriteRule extends EnterpriseRule {
    public HibernateReadOnlyCacheWriteRule() {
        super(RuleCodes.HIBERNATE_READ_ONLY_CACHE_WRITE_RULE_CODE,
                "Изменяемая сущность использует кеш Hibernate только для чтения",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        HibernateCaches.readOnly(scan);
    }
}

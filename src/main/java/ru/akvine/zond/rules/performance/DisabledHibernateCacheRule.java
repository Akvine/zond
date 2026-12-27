package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.hibernate.HibernateCaches;

@Component
public class DisabledHibernateCacheRule extends EnterpriseRule {
    public DisabledHibernateCacheRule() {
        super(RuleCodes.DISABLED_HIBERNATE_CACHE_RULE_CODE,
                "Настройки Hibernate отключают кеш, запрошенный в коде",
                ErrorLevel.MINOR, ErrorType.PERFORMANCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        HibernateCaches.ineffective(scan);
    }
}

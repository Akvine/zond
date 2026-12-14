package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CacheFacts;
import ru.akvine.zond.rules.support.Review;

import java.util.HashMap;
import java.util.Map;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class CacheKeyCollisionRule extends EnterpriseRule {
    public CacheKeyCollisionRule() {
        super(RuleCodes.CACHE_KEY_COLLISION_RULE_CODE,
                "Два метода используют пересекающиеся ключи кеша для несовместимых типов",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        Map<String, CacheFacts.Entry> keys = new HashMap<>();
        for (CacheFacts.Entry entry : CacheFacts.entries(scan, "Cacheable")) {
            if (entry.key().isEmpty()) {
                continue;
            }
            CacheFacts.Entry first = keys.putIfAbsent(entry.region() + "/" + entry.key(), entry);
            if (first != null && !first.method().getType().equals(entry.method().getType())) {
                scan.report(
                        entry.annotation(),
                        "Кеш "
                                + entry.region()
                                + " общий для "
                                + first.method().getNameAsString()
                                + " и "
                                + entry.method().getNameAsString()
                                + ". Разделите ключи");
            }
        }
    }
}

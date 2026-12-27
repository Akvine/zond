package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CacheFacts;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cache.CacheKey;
import ru.akvine.zond.rules.support.cache.CacheOperations;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
public class CacheKeyCollisionRule extends EnterpriseRule {
    public CacheKeyCollisionRule() {
        super(RuleCodes.CACHE_KEY_COLLISION_RULE_CODE,
                "Два метода используют пересекающиеся ключи кеша для несовместимых типов",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    public record Bucket(CacheOperations.Region region, String shape) {
    }

    @Override
    public void inspect(Review scan) {
        Map<Bucket, List<CacheFacts.Entry>> keys = new HashMap<>();
        for (CacheFacts.Entry entry : CacheFacts.entries(scan)) {
            if (!entry.unconditional() || entry.operation().kind().equals(CacheOperations.EVICT)
                    || entry.payload().equals("void") || entry.payload().equals("Object")) {
                continue;
            }
            Bucket bucket = new Bucket(entry.region(), entry.key().shape());
            List<CacheFacts.Entry> group = keys.computeIfAbsent(bucket, ignored -> new ArrayList<>());
            for (CacheFacts.Entry prior : group) {
                if (prior.method() != entry.method() && (prior.reader() || entry.reader())
                        && !prior.payload().equals(entry.payload())
                        && prior.key().compare(entry.key()) == CacheKey.Match.SAME) {
                    scan.report(entry.annotation(), "Кеш " + entry.region().name() + " общий для "
                            + prior.method().getNameAsString() + " и " + entry.method().getNameAsString()
                            + ". Типы " + prior.payload() + " и " + entry.payload() + ". Разделите ключи");
                    break;
                }
            }
            group.add(entry);
        }
    }
}

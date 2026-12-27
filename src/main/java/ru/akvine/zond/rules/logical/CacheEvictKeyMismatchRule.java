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

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Component
public class CacheEvictKeyMismatchRule extends EnterpriseRule {
    public CacheEvictKeyMismatchRule() {
        super(RuleCodes.CACHE_EVICT_KEY_MISMATCH_RULE_CODE,
                "Ключ CacheEvict несовместим с ключом чтения кеша",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        Map<CacheOperations.Region, List<CacheFacts.Entry>> readers = CacheFacts.entries(scan, CacheOperations.READ)
                .stream().collect(Collectors.groupingBy(CacheFacts.Entry::region));
        for (CacheFacts.Entry evict : CacheFacts.entries(scan, CacheOperations.EVICT)) {
            if (!evict.unconditional()) {
                continue;
            }
            List<CacheFacts.Entry> matches = readers.getOrDefault(evict.region(), List.of());
            if (!matches.isEmpty() && matches.stream().allMatch(reader -> reader.unconditional()
                    && reader.key().compare(evict.key()) == CacheKey.Match.DIFFERENT)) {
                scan.report(evict.annotation(), "Проверьте ключ для " + evict.region().name()
                        + " в " + matches.getFirst().method().getNameAsString());
            }
        }
    }
}

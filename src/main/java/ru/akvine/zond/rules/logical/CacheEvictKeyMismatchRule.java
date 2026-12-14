package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CacheFacts;
import ru.akvine.zond.rules.support.Review;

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
    protected void inspect(Review scan) {
        Map<String, List<CacheFacts.Entry>> readers = CacheFacts.entries(scan, "Cacheable").stream()
                .collect(Collectors.groupingBy(CacheFacts.Entry::region));
        for (CacheFacts.Entry evict : CacheFacts.entries(scan, "CacheEvict")) {
            if (evict.key().isEmpty()) {
                continue;
            }
            List<CacheFacts.Entry> matches = readers.getOrDefault(evict.region(), List.of());
            if (matches.size() == 1
                    && !matches.getFirst().key().isEmpty()
                    && !matches.getFirst().key().equals(evict.key())) {
                scan.report(
                        evict.annotation(),
                        "Проверьте ключ для "
                                + evict.region()
                                + " в "
                                + matches.getFirst().method().getNameAsString());
            }
        }
    }
}

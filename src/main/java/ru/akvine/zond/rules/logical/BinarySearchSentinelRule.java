package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.algorithms.SearchResults;

@Component
public class BinarySearchSentinelRule extends EnterpriseRule {
    public BinarySearchSentinelRule() {
        super(RuleCodes.BINARY_SEARCH_SENTINEL_RULE_CODE,
                "Код возврата двоичного поиска проверяется как обычный индекс с единственным признаком отсутствия",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        SearchResults.sentinels(scan);
    }
}

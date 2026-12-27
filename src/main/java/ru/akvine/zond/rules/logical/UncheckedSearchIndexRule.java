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
public class UncheckedSearchIndexRule extends EnterpriseRule {
    public UncheckedSearchIndexRule() {
        super(RuleCodes.UNCHECKED_SEARCH_INDEX_RULE_CODE,
                "Возможное отрицательное значение binarySearch используется как индекс",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        SearchResults.indexes(scan);
    }
}

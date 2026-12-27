package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.algorithms.SearchInput;

@Component
public class UnsortedBinarySearchRule extends EnterpriseRule {
    public UnsortedBinarySearchRule() {
        super(RuleCodes.UNSORTED_BINARY_SEARCH_RULE_CODE,
                "Двоичный поиск выполняется по неупорядоченному диапазону",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        SearchInput.inspect(scan);
    }
}

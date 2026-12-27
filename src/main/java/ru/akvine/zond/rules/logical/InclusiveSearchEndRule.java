package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.algorithms.Bisections;

@Component
public class InclusiveSearchEndRule extends EnterpriseRule {
    public InclusiveSearchEndRule() {
        super(RuleCodes.INCLUSIVE_SEARCH_END_RULE_CODE,
                "Включительная граница двоичного поиска совпадает с размером контейнера",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        Bisections.inspect(scan, Bisections.Kind.END);
    }
}

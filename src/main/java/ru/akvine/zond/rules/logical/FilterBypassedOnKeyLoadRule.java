package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.hibernate.HibernateFilters;

@Component
public class FilterBypassedOnKeyLoadRule extends EnterpriseRule {
    public FilterBypassedOnKeyLoadRule() {
        super(RuleCodes.FILTER_BYPASSED_ON_KEY_LOAD_RULE_CODE,
                "Фильтр Hibernate не распространяется на чтение по идентификатору",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        HibernateFilters.inspect(scan, true);
    }
}

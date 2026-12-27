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
public class HibernateFilterParametersRule extends EnterpriseRule {
    public HibernateFilterParametersRule() {
        super(RuleCodes.HIBERNATE_FILTER_PARAMETERS_RULE_CODE,
                "Параметры фильтра Hibernate расходятся с объявлением или вызовом",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        HibernateFilters.inspect(scan, false);
    }
}

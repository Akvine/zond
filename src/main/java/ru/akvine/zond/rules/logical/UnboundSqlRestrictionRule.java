package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.hibernate.SoftDeleteVisibility;

@Component
public class UnboundSqlRestrictionRule extends EnterpriseRule {
    public UnboundSqlRestrictionRule() {
        super(RuleCodes.UNBOUND_SQL_RESTRICTION_RULE_CODE,
                "Статическое ограничение Hibernate содержит параметры запроса",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        SoftDeleteVisibility.restrictions(scan);
    }
}

package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cql.CqlChecks;

@Component
public class CqlWriteRestrictionRule extends EnterpriseRule {
    public CqlWriteRestrictionRule() {
        super(RuleCodes.CQL_WRITE_RESTRICTION_RULE_CODE,
                "Проверяет ограничения WHERE при обновлении или удалении строк Cassandra",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CqlChecks.inspect(scan, CqlChecks.Kind.WRITE_RESTRICTION);
    }
}

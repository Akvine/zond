package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.jdbc.JdbcStatements;

@Component
public class InvalidStatementLimitRule extends EnterpriseRule {
    public InvalidStatementLimitRule() {
        super(RuleCodes.INVALID_STATEMENT_LIMIT_RULE_CODE,
                "Для ограничения JDBC Statement задано отрицательное число",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        JdbcStatements.limits(scan);
    }
}

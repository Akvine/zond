package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.JdbcResults;
import ru.akvine.zond.rules.support.Review;

@Component
public class JdbcColumnTypeMismatchRule extends EnterpriseRule {
    public JdbcColumnTypeMismatchRule() {
        super(RuleCodes.JDBC_COLUMN_TYPE_MISMATCH_RULE_CODE,
                "SQL-колонка и Java-тип результата несовместимы",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        JdbcResults.inspect(scan, JdbcResults.Kind.TYPE);
    }
}

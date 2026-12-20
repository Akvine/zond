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
public class JdbcScalarProjectionRule extends EnterpriseRule {
    public JdbcScalarProjectionRule() {
        super(RuleCodes.JDBC_SCALAR_PROJECTION_RULE_CODE,
                "Число колонок SELECT несовместимо со скалярным чтением",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        JdbcResults.inspect(scan, JdbcResults.Kind.SCALAR_WIDTH);
    }
}

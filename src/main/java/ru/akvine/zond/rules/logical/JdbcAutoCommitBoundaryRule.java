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
public class JdbcAutoCommitBoundaryRule extends EnterpriseRule {
    public JdbcAutoCommitBoundaryRule() {
        super(RuleCodes.JDBC_AUTO_COMMIT_BOUNDARY_RULE_CODE,
                "Ручная операция JDBC выполняется при включённом autoCommit",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        JdbcStatements.autoCommit(scan);
    }
}

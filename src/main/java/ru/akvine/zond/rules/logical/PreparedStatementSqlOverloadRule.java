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
public class PreparedStatementSqlOverloadRule extends EnterpriseRule {
    public PreparedStatementSqlOverloadRule() {
        super(RuleCodes.PREPARED_STATEMENT_SQL_OVERLOAD_RULE_CODE,
                "Готовый JDBC-запрос вызван с повторной передачей SQL",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        JdbcStatements.prepared(scan);
    }
}

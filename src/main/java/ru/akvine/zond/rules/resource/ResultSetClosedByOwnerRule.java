package ru.akvine.zond.rules.resource;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.jdbc.JdbcCursors;

@Component
public class ResultSetClosedByOwnerRule extends EnterpriseRule {
    public ResultSetClosedByOwnerRule() {
        super(RuleCodes.RESULT_SET_CLOSED_BY_OWNER_RULE_CODE,
                "Предыдущий ResultSet используется после закрытия его владельцем",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        JdbcCursors.inspect(scan, JdbcCursors.Kind.CLOSED_BY_OWNER);
    }
}

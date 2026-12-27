package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.jdbc.JdbcCursors;

@Component
public class ResultSetWithoutCurrentRowRule extends EnterpriseRule {
    public ResultSetWithoutCurrentRowRule() {
        super(RuleCodes.RESULT_SET_WITHOUT_CURRENT_ROW_RULE_CODE,
                "Чтение ResultSet без текущей строки",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        JdbcCursors.inspect(scan, JdbcCursors.Kind.POSITION);
    }
}

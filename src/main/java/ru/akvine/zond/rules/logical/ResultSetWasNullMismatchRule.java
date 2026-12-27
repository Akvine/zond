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
public class ResultSetWasNullMismatchRule extends EnterpriseRule {
    public ResultSetWasNullMismatchRule() {
        super(RuleCodes.RESULT_SET_WAS_NULL_MISMATCH_RULE_CODE,
                "Проверка wasNull не соответствует последнему чтению колонки",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        JdbcCursors.inspect(scan, JdbcCursors.Kind.NULL_INDICATOR);
    }
}

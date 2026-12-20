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
public class ResultSetColumnIndexRule extends EnterpriseRule {
    public ResultSetColumnIndexRule() {
        super(RuleCodes.RESULT_SET_COLUMN_INDEX_RULE_CODE,
                "Индекс чтения ResultSet выходит за пределы проекции",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        JdbcResults.inspect(scan, JdbcResults.Kind.INDEX);
    }
}

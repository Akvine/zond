package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.sql.RelationalQueries;

@Component
public class SetOperationProjectionWidthRule extends EnterpriseRule {
    public SetOperationProjectionWidthRule() {
        super(RuleCodes.SET_OPERATION_PROJECTION_WIDTH_RULE_CODE,
                "Операнды UNION, INTERSECT или EXCEPT возвращают разное число полей",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        RelationalQueries.inspect(scan, RelationalQueries.Kind.SET_WIDTH);
    }
}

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
public class OuterJoinRejectedRowRule extends EnterpriseRule {
    public OuterJoinRejectedRowRule() {
        super(RuleCodes.OUTER_JOIN_REJECTED_ROW_RULE_CODE,
                "Условие внешнего соединения отбрасывает строки без совпадения",
                ErrorLevel.MINOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        RelationalQueries.inspect(scan, RelationalQueries.Kind.OUTER_FILTER);
    }
}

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
public class RecursiveQueryCycleRule extends EnterpriseRule {
    public RecursiveQueryCycleRule() {
        super(RuleCodes.RECURSIVE_QUERY_CYCLE_RULE_CODE,
                "Рекурсивный обход связи UNION ALL может повторно посещать одни и те же строки",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        RelationalQueries.inspect(scan, RelationalQueries.Kind.RECURSION);
    }
}

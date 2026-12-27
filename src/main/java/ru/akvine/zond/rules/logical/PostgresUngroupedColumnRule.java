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
public class PostgresUngroupedColumnRule extends EnterpriseRule {
    public PostgresUngroupedColumnRule() {
        super(RuleCodes.POSTGRES_UNGROUPED_COLUMN_RULE_CODE,
                "Колонка не входит в GROUP BY и не зависит от сгруппированного первичного ключа",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        RelationalQueries.inspect(scan, RelationalQueries.Kind.GROUPING);
    }
}

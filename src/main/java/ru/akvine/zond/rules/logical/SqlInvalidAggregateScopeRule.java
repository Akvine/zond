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
public class SqlInvalidAggregateScopeRule extends EnterpriseRule {
    public SqlInvalidAggregateScopeRule() {
        super(RuleCodes.SQL_INVALID_AGGREGATE_SCOPE_RULE_CODE,
                "Агрегат вложен в агрегат или стоит в недопустимой части запроса",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        RelationalQueries.inspect(scan, RelationalQueries.Kind.AGGREGATE);
    }
}

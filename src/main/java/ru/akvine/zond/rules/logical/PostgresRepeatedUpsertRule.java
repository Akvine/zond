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
public class PostgresRepeatedUpsertRule extends EnterpriseRule {
    public PostgresRepeatedUpsertRule() {
        super(RuleCodes.POSTGRES_REPEATED_UPSERT_RULE_CODE,
                "Один INSERT с ON CONFLICT DO UPDATE может дважды изменить одну строку",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        RelationalQueries.inspect(scan, RelationalQueries.Kind.UPSERT_REPEAT);
    }
}

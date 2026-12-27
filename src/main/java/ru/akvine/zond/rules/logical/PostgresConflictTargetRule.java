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
public class PostgresConflictTargetRule extends EnterpriseRule {
    public PostgresConflictTargetRule() {
        super(RuleCodes.POSTGRES_CONFLICT_TARGET_RULE_CODE,
                "Для ON CONFLICT не задан подходящий уникальный ключ",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        RelationalQueries.inspect(scan, RelationalQueries.Kind.CONFLICT_KEY);
    }
}

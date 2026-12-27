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
public class PostgresAmbiguousUpdateRule extends EnterpriseRule {
    public PostgresAmbiguousUpdateRule() {
        super(RuleCodes.POSTGRES_AMBIGUOUS_UPDATE_RULE_CODE,
                "UPDATE FROM может взять значение из нескольких подходящих строк источника",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        RelationalQueries.inspect(scan, RelationalQueries.Kind.UPDATE_FROM);
    }
}

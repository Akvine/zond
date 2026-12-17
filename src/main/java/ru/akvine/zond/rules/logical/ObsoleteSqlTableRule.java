package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.SchemaContracts;
import ru.akvine.zond.rules.support.Review;

@Component
public class ObsoleteSqlTableRule extends EnterpriseRule {
    public ObsoleteSqlTableRule() {
        super(RuleCodes.OBSOLETE_SQL_TABLE_RULE_CODE,
                "SQL обращается к удалённой или переименованной таблице",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        SchemaContracts.inspect(scan, SchemaContracts.Kind.OBSOLETE_SQL_TABLE);
    }
}

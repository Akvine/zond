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
public class UnknownSqlColumnRule extends EnterpriseRule {
    public UnknownSqlColumnRule() {
        super(RuleCodes.UNKNOWN_SQL_COLUMN_RULE_CODE,
                "Явная колонка SQL отсутствует в известной схеме таблицы",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        SchemaContracts.inspect(scan, SchemaContracts.Kind.UNKNOWN_SQL_COLUMN);
    }
}

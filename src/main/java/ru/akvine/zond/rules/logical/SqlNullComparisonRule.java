package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SchemaContracts;

@Component
public class SqlNullComparisonRule extends EnterpriseRule {
    public SqlNullComparisonRule() {
        super(RuleCodes.SQL_NULL_COMPARISON_RULE_CODE,
                "Сравнение с NULL в условии SQL или JPQL",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        SchemaContracts.inspect(scan, SchemaContracts.Kind.NULL_COMPARISON);
    }
}

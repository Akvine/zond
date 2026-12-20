package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.JdbcResults;
import ru.akvine.zond.rules.support.Review;

@Component
public class NullableAggregateUnboxingRule extends EnterpriseRule {
    public NullableAggregateUnboxingRule() {
        super(RuleCodes.NULLABLE_AGGREGATE_UNBOXING_RULE_CODE,
                "Результат агрегатной функции может быть NULL при распаковке",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        JdbcResults.inspect(scan, JdbcResults.Kind.NULL_AGGREGATE);
    }
}

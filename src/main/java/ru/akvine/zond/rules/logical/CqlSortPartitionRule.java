package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cql.CqlChecks;

@Component
public class CqlSortPartitionRule extends EnterpriseRule {
    public CqlSortPartitionRule() {
        super(RuleCodes.CQL_SORT_PARTITION_RULE_CODE,
                "Проверяет равенства и IN по всем частям ключа партиции при сортировке в Cassandra",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CqlChecks.inspect(scan, CqlChecks.Kind.PARTITION_ORDER);
    }
}

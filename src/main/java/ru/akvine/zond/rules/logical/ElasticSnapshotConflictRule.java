package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.nosql.ElasticPagination;

@Component
public class ElasticSnapshotConflictRule extends EnterpriseRule {
    public ElasticSnapshotConflictRule() {
        super(RuleCodes.ELASTIC_SNAPSHOT_CONFLICT_RULE_CODE,
                "Ищет несовместимые с PIT параметры Elasticsearch",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ElasticPagination.inspect(scan, ElasticPagination.Kind.PIT);
    }
}

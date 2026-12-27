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
public class ElasticScrollConflictRule extends EnterpriseRule {
    public ElasticScrollConflictRule() {
        super(RuleCodes.ELASTIC_SCROLL_CONFLICT_RULE_CODE,
                "Ищет несовместимые с прокруткой параметры Elasticsearch",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ElasticPagination.inspect(scan, ElasticPagination.Kind.SCROLL);
    }
}

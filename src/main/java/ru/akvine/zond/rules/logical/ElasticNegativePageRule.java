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
public class ElasticNegativePageRule extends EnterpriseRule {
    public ElasticNegativePageRule() {
        super(RuleCodes.ELASTIC_NEGATIVE_PAGE_RULE_CODE,
                "Проверяет отрицательные from и size в запросе Elasticsearch",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ElasticPagination.inspect(scan, ElasticPagination.Kind.NEGATIVE);
    }
}

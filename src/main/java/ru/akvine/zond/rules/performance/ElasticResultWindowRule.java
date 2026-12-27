package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.nosql.ElasticPagination;

@Component
public class ElasticResultWindowRule extends EnterpriseRule {
    public ElasticResultWindowRule() {
        super(RuleCodes.ELASTIC_RESULT_WINDOW_RULE_CODE,
                "Проверяет превышение стандартного окна результатов Elasticsearch",
                ErrorLevel.MINOR, ErrorType.PERFORMANCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ElasticPagination.inspect(scan, ElasticPagination.Kind.WINDOW);
    }
}

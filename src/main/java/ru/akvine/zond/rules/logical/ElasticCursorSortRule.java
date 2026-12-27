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
public class ElasticCursorSortRule extends EnterpriseRule {
    public ElasticCursorSortRule() {
        super(RuleCodes.ELASTIC_CURSOR_SORT_RULE_CODE,
                "Сверяет значения курсора с числом полей сортировки Elasticsearch",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ElasticPagination.inspect(scan, ElasticPagination.Kind.SORT);
    }
}

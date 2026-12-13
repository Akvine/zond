package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.PersistenceFlow;
import ru.akvine.zond.rules.support.Review;

@Component
public class QueryBeforeExplicitFlushRule extends EnterpriseRule {
    public QueryBeforeExplicitFlushRule() {
        super(RuleCodes.QUERY_BEFORE_EXPLICIT_FLUSH_RULE_CODE,
                "Запрос при отложенном flush может прочитать прежние значения",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        PersistenceFlow.inspect(scan, PersistenceFlow.Kind.QUERY_BEFORE_EXPLICIT_FLUSH);
    }
}

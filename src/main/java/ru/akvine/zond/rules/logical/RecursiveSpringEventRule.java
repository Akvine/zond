package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.EnterpriseAnalysis;
import ru.akvine.zond.rules.support.Review;

@Component
public class RecursiveSpringEventRule extends EnterpriseRule {
    public RecursiveSpringEventRule() {
        super(RuleCodes.RECURSIVE_SPRING_EVENT_RULE_CODE,
                "Цикл синхронной публикации событий Spring",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        EnterpriseAnalysis.inspect(scan, EnterpriseAnalysis.Kind.RECURSIVE_SPRING_EVENT);
    }
}

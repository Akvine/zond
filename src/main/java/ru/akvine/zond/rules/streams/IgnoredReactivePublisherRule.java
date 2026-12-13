package ru.akvine.zond.rules.streams;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.ReactiveFacts;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class IgnoredReactivePublisherRule extends EnterpriseRule {
    public IgnoredReactivePublisherRule() {
        super(RuleCodes.IGNORED_REACTIVE_PUBLISHER_RULE_CODE,
                "Результат холодной реактивной операции отброшен без подписки",
                ErrorLevel.CRITICAL, ErrorType.STREAM, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("save", "saveAll", "delete", "deleteAll", "deleteById", "insert", "update", "remove",
                "fromRunnable", "defer", "fromCallable", "bodyToMono", "bodyToFlux", "toBodilessEntity")
                .filter(Evidence::discarded).filter(c -> ReactiveFacts.source(scan, c))
                .forEach(c -> scan.report(c, "Включите результат " + c.getNameAsString() + " в возвращаемую цепочку"));
    }
}

package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ReactiveFacts;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class MultipleColdPublisherSubscriptionsRule extends EnterpriseRule {
    public MultipleColdPublisherSubscriptionsRule() {
        super(RuleCodes.MULTIPLE_COLD_PUBLISHER_SUBSCRIPTIONS_RULE_CODE,
                "Повторная подписка заново запускает холодную операцию",
                ErrorLevel.CRITICAL, ErrorType.STREAM, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("subscribe", "block", "blockLast", "blockFirst").forEach(end ->
                end.getScope().flatMap(LocalTypes::findInitializer).filter(i -> i instanceof MethodCallExpr start
                        && ReactiveFacts.source(scan, start) && !named(start, "just", "empty", "error", "range", "fromIterable"))
                        .ifPresent(init -> method(end).stream().flatMap(Evidence::inside)
                                .filter(prev -> named(prev, "subscribe", "block", "blockFirst", "blockLast") && before(prev, end)
                                        && sameReceiver(prev, end)).findFirst()
                                .ifPresent(prev -> scan.report(end, "Проверьте повторное выполнение " + receiver(end)))));
    }
}

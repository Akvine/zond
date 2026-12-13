package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ReactiveFacts;
import ru.akvine.zond.rules.support.Review;

import java.util.List;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class ReactiveUnboundedConcurrencyRule extends EnterpriseRule {
    public ReactiveUnboundedConcurrencyRule() {
        super(RuleCodes.REACTIVE_UNBOUNDED_CONCURRENCY_RULE_CODE,
                "Для реактивного запуска операций задана практически неограниченная конкурентность",
                ErrorLevel.MAJOR, ErrorType.PERFORMANCE, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("flatMap", "flatMapSequential", "merge").filter(c -> c.getArguments().size() >= 2)
                .filter(c -> ref(c.getArgument(1)).equals("Integer.MAX_VALUE") || positive(literal(c.getArgument(1))) > value(LIMIT))
                .filter(c -> receiver(c).equals("Flux") || ReactiveFacts.onPublisher(scan, c))
                .forEach(c -> scan.report(c, "Сверьте число параллельных операций с ёмкостью пула соединений"));
    }

    private static final RuleParameter LIMIT = new RuleParameter("max-concurrency", 1024,
            "Максимальное явно заданное число параллельных операций");
    @Override public List<RuleParameter> parameters() { return List.of(LIMIT); }
}

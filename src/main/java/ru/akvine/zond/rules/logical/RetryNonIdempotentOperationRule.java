package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.StringLiteralExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.HttpCalls;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionFacts;

import java.util.regex.Pattern;
import java.util.Set;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class RetryNonIdempotentOperationRule extends EnterpriseRule {
    private static final Pattern IDEMPOTENCY = Pattern.compile("(?i).*idempoten.*|requestId");

    public RetryNonIdempotentOperationRule() {
        super(RuleCodes.RETRY_NON_IDEMPOTENT_OPERATION_RULE_CODE,
                "Повтор внешней записи без видимого ключа идемпотентности",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods().filter(m -> Annotations.has(m, "Retryable") && TransactionFacts.attempts(m) != 1)
                .filter(m -> !Annotations.has(m, "Idempotent"))
                .filter(m -> m.getParameters().stream().noneMatch(p -> IDEMPOTENCY.matcher(p.getNameAsString()).matches()))
                .filter(m -> m.findFirst(StringLiteralExpr.class, s -> s.asString().equalsIgnoreCase("Idempotency-Key")).isEmpty())
                .forEach(m -> inside(m).filter(c -> named(c, "postForObject", "postForEntity", "postForLocation")
                        && HttpCalls.describeKnownClient(c).isPresent()
                        || target(scan, c).filter(t -> Annotations.hasAny(t, Set.of("PostMapping", "PostExchange", "POST"))
                        && !Annotations.has(t, "Idempotent")).isPresent())
                        .forEach(c -> scan.report(c, "Проверьте защиту от повторного выполнения POST на стороне получателя")));
    }
}

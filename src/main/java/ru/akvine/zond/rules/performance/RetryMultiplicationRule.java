package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionFacts;
import ru.akvine.zond.rules.support.TransactionScopes;

import java.math.BigInteger;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class RetryMultiplicationRule extends EnterpriseRule {
    public RetryMultiplicationRule() {
        super(RuleCodes.RETRY_MULTIPLICATION_RULE_CODE,
                "Вложенные политики повторов перемножают число попыток",
                ErrorLevel.MAJOR, ErrorType.PERFORMANCE, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods()
                .filter(m -> TransactionFacts.attempts(m) > 1)
                .forEach(
                        m -> {
                            for (CallGraph.Call edge : scan.graph().callsFrom(m)) {
                                long inner = TransactionFacts.attempts(edge.target());
                                if (inner <= 1
                                        || !TransactionScopes.throughProxy(
                                                edge.site(), edge.target())
                                        || CodeContexts.isDeferred(edge.site())
                                        || TransactionScopes.isAsync(edge.target())) {
                                    continue;
                                }
                                long outer = TransactionFacts.attempts(m);
                                scan.report(
                                        edge.site(),
                                        m.getNameAsString()
                                                + " → "
                                                + edge.target().getNameAsString()
                                                + ". Максимальное число попыток — "
                                                + outer
                                                + " × "
                                                + inner
                                                + " = "
                                                + BigInteger.valueOf(outer)
                                                        .multiply(BigInteger.valueOf(inner)));
                            }
                        });
    }
}

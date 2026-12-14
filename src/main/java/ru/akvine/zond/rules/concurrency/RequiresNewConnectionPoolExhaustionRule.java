package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionalAnnotations;
import ru.akvine.zond.rules.support.TransactionFacts;
import ru.akvine.zond.rules.support.TransactionScopes;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class RequiresNewConnectionPoolExhaustionRule extends EnterpriseRule {
    public RequiresNewConnectionPoolExhaustionRule() {
        super(RuleCodes.REQUIRES_NEW_CONNECTION_POOL_EXHAUSTION_RULE_CODE,
                "Вложенной транзакции может не хватить соединений HikariCP",
                ErrorLevel.CRITICAL, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        long size = scan.setting("spring.datasource.hikari.maximum-pool-size").map(Evidence::positive).orElse(-1L);
        if (size < 1) {
            return;
        }
        long parallel = scan.setting("spring.task.execution.pool.core-size").map(Evidence::positive).orElse(1L);
        scan.methods().filter(m -> TransactionalAnnotations.transactionOf(m).isPresent())
                .filter(m -> size == 1 || TransactionScopes.isAsync(m) && parallel >= size)
                .forEach(m -> scan.graph().callsFrom(m).stream()
                        .filter(c -> TransactionFacts.requiresNew(c.target()) && TransactionScopes.throughProxy(c.site(), c.target()))
                        .filter(c -> !TransactionScopes.isAsync(c.target()) && !CodeContexts.isDeferred(c.site()))
                        .filter(c -> TransactionFacts.manager(m).equals(TransactionFacts.manager(c.target())))
                        .forEach(c -> scan.report(c.site(), "Размер пула — " + size
                                + ". REQUIRES_NEW может запросить второе соединение до освобождения первого")));
    }
}

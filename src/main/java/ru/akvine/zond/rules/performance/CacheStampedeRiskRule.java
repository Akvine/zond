package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CacheFacts;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.HttpCalls;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cache.CacheInputs;
import ru.akvine.zond.rules.support.cache.CacheOperations;
import ru.akvine.zond.rules.support.cache.CacheRepository;

import static ru.akvine.zond.rules.support.Evidence.inside;

@Component
public class CacheStampedeRiskRule extends EnterpriseRule {
    public CacheStampedeRiskRule() {
        super(RuleCodes.CACHE_STAMPEDE_RISK_RULE_CODE,
                "Дорогая загрузка кеша допускает одновременные обращения по одному ключу",
                ErrorLevel.MAJOR, ErrorType.PERFORMANCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        for (CacheFacts.Entry entry : CacheFacts.entries(scan, CacheOperations.READ)) {
            if (entry.operation().sync() || entry.method().isSynchronized() || entry.operation().conditional()) {
                continue;
            }
            boolean fetch = CacheInputs.of(scan, entry.method()).loads().stream()
                    .anyMatch(read -> unprotected(read) && CacheRepository.costly(scan, read));
            if (fetch || inside(entry.method()).anyMatch(call -> HttpCalls.describeKnownClient(call).isPresent()
                    && unprotected(call))) {
                scan.report(entry.annotation(), "Проверьте объединение одновременных запросов к "
                        + entry.region().name() + " при промахе. Область действия sync зависит от провайдера");
            }
        }
    }

    private boolean unprotected(MethodCallExpr call) {
        return !CodeContexts.isUnderExplicitLock(call) && call.findAncestor(SynchronizedStmt.class).isEmpty()
                && !CodeContexts.isDeferred(call);
    }
}

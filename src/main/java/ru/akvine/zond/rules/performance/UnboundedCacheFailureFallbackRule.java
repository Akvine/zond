package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cache.CacheAccess;
import ru.akvine.zond.rules.support.cache.CacheCommands;
import ru.akvine.zond.rules.support.cache.CacheRepository;

@Component
public class UnboundedCacheFailureFallbackRule extends EnterpriseRule {
    public UnboundedCacheFailureFallbackRule() {
        super(RuleCodes.UNBOUNDED_CACHE_FAILURE_FALLBACK_RULE_CODE,
                "При отказе кеша запросы переходят прямо в БД без видимого ограничения нагрузки",
                ErrorLevel.MINOR, ErrorType.PERFORMANCE, Confidence.SUSPICION);
    }

    private static final Set<String> LIMITS = Set.of("RateLimiter", "Bulkhead", "ConcurrencyLimit", "SemaphoreLimit");
    private static final Set<String> FAILURES = Set.of("Throwable", "Exception", "RuntimeException",
            "DataAccessException", "RedisException", "RedisConnectionFailureException", "CacheException");

    @Override
    public void inspect(Review scan) {
        for (CacheCommands flow : CacheCommands.of(scan)) {
            MethodDeclaration method = flow.method();
            if (method.isSynchronized() || Annotations.hasAny(method, LIMITS)
                    || method.findAncestor(ClassOrInterfaceDeclaration.class)
                    .filter(owner -> Annotations.hasAny(owner, LIMITS)).isPresent()) {
                continue;
            }
            flow.matching("get").filter(CacheAccess::redis)
                    .forEach(read -> CodeContexts.catchingClause(read.site(), FAILURES)
                            .ifPresent(failure -> fallback(scan, method, failure)));
        }
    }

    private void fallback(Review scan, MethodDeclaration method, CatchClause failure) {
        for (ReturnStmt exit : failure.getBody().findAll(ReturnStmt.class)) {
            if (Nodes.isInNestedScope(exit, method) || ConstantValues.isUnreachable(exit, method)) {
                continue;
            }
            MethodCallExpr load = exit.getExpression().map(Nodes::unwrap).filter(MethodCallExpr.class::isInstance)
                    .map(MethodCallExpr.class::cast).filter(CacheRepository::isRead).orElse(null);
            if (load == null || CodeContexts.isUnderExplicitLock(load)
                    || load.findAncestor(SynchronizedStmt.class).isPresent()) {
                continue;
            }
            if (Evidence.inside(method).noneMatch(call -> Evidence.before(call, load)
                    && Evidence.named(call, "acquire", "tryAcquire", "acquirePermission", "tryAcquirePermission",
                            "tryAcquirePermit", "waitForPermission", "acquireUninterruptibly")
                    && Set.of("Bulkhead", "RateLimiter", "Semaphore").contains(Evidence.receiverType(call)))) {
                scan.report(load, "Проверьте общий лимит параллельных обращений и резерв пула для "
                        + load.getNameAsString() + " на случай массовых ошибок Redis");
            }
        }
    }
}

package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Loggers;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cache.CacheAccess;
import ru.akvine.zond.rules.support.cache.CacheCommands;
import ru.akvine.zond.rules.support.cache.CacheRepository;

@Component
public class LostCacheInvalidationRule extends EnterpriseRule {
    public LostCacheInvalidationRule() {
        super(RuleCodes.LOST_CACHE_INVALIDATION_RULE_CODE,
                "Ошибка сброса кеша после записи в БД остаётся без повторной обработки",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    private static final Set<String> FAILURES = Set.of("Throwable", "Exception", "RuntimeException",
            "DataAccessException", "RedisException", "RedisConnectionFailureException", "CacheException");

    @Override
    public void inspect(Review scan) {
        for (CacheCommands group : CacheCommands.of(scan)) {
            group.matching("evict", "invalidate", "evictIfPresent", "clear", "invalidateAll", "delete", "unlink")
                    .forEach(clear -> CodeContexts.catchingClause(clear.site(), FAILURES)
                            .filter(this::ignored)
                            .ifPresent(failure -> inspect(scan, group, clear, failure)));
        }
    }

    private boolean ignored(CatchClause failure) {
        return failure.getBody().getStatements().stream().allMatch(statement -> statement.isEmptyStmt()
                || statement instanceof ReturnStmt result && result.getExpression().isEmpty()
                || statement instanceof ExpressionStmt action && action.getExpression() instanceof MethodCallExpr call
                && Loggers.isLogCall(call));
    }

    private void inspect(Review scan, CacheCommands group, CacheAccess clear, CatchClause failure) {
        if (group.matching("evict", "delete", "invalidate", "unlink", "put", "set").anyMatch(retry ->
                retry.sameEntry(clear) && Evidence.before(failure, retry.site()))) {
            return;
        }
        Evidence.inside(group.method()).filter(call -> Evidence.before(call, clear.site())
                        && !Nodes.isInNestedScope(call, group.method()) && !ConstantValues.isUnreachable(call, group.method())
                        && CacheRepository.isWrite(call)).findFirst().ifPresent(save -> {
            List<Violation.Step> path = scan.explainPaths() ? List.of(scan.step(save, "Изменение данных", 0),
                    scan.step(clear.site(), "Сброс кеша", 0), scan.step(failure, "Ошибка остаётся локальной", 0))
                    : List.of();
            scan.report(clear.site(), "В обработчике сбоя после " + save.getNameAsString()
                    + " нет повторной доставки или передачи ошибки вызывающему коду."
                    + " Проверьте очередь повторов и срок жизни старого значения", path);
        });
    }
}

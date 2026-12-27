package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cache.CacheAccess;
import ru.akvine.zond.rules.support.cache.CacheCommands;

@Component
public class RedisLockReleaseRule extends EnterpriseRule {
    private static final Pattern LEASE = Pattern.compile(
            "(?:^|[^a-zA-Z]|(?<=[a-z])(?=[A-Z]))(?i:lock|mutex|lease)(?:$|[^a-z]|Key|Id)");

    public RedisLockReleaseRule() {
        super(RuleCodes.REDIS_LOCK_RELEASE_RULE_CODE,
                "Снятие блокировки Redis не проверяет владельца атомарно",
                ErrorLevel.CRITICAL, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        for (CacheCommands flow : CacheCommands.of(scan)) {
            flow.matching("setIfAbsent").filter(lock -> lock.redis() && lock.site().getArguments().size() >= 3)
                    .filter(lock -> lease(flow, lock))
                    .forEach(lock -> flow.matching("delete", "unlink", "getAndDelete")
                            .filter(remove -> lock.sameEntry(remove) && Evidence.before(lock.site(), remove.site()))
                            .filter(remove -> !flow.watched(lock, remove) && !checkedRelease(flow, lock, remove))
                            .findFirst().ifPresent(remove -> {
                                List<Violation.Step> steps = scan.explainPaths() ? List.of(
                                        scan.step(lock.site(), "Захват с ограниченным сроком действия", 0),
                                        scan.step(remove.site(), "Удаление по прежнему ключу", 0)) : List.of();
                                scan.report(remove.site(), "После истечения срока ключ может занять другой поток."
                                        + " Выполняйте сравнение токена владельца и удаление одной операцией", steps);
                            }));
        }
    }

    private boolean lease(CacheCommands flow, CacheAccess lock) {
        String name = flow.method().getNameAsString() + " " + lock.site().getArgument(0);
        return LEASE.matcher(name).find()
                || lock.site().findAncestor(IfStmt.class).isPresent()
                && flow.method().findFirst(TryStmt.class, statement -> statement.getFinallyBlock().isPresent()
                && Evidence.before(lock.site(), statement)).isPresent();
    }

    private boolean checkedRelease(CacheCommands flow, CacheAccess lock, CacheAccess remove) {
        return flow.matching("get").anyMatch(read -> read.sameEntry(remove)
                && Evidence.between(lock.site(), read.site(), remove.site()) && flow.watched(read, remove));
    }
}

package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.HttpCalls;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cache.CacheAccess;
import ru.akvine.zond.rules.support.cache.CacheCommands;
import ru.akvine.zond.rules.support.cache.CacheRepository;

@Component
public class CacheMissNotRecheckedRule extends EnterpriseRule {
    public CacheMissNotRecheckedRule() {
        super(RuleCodes.CACHE_MISS_NOT_RECHECKED_RULE_CODE,
                "После получения блокировки загрузчик не перепроверяет промах в кеше",
                ErrorLevel.MAJOR, ErrorType.PERFORMANCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        for (CacheCommands flow : CacheCommands.of(scan)) {
            flow.matching("put", "set").filter(write -> write.site().getArguments().size() >= 2)
                    .forEach(write -> inspect(scan, flow, write));
        }
    }

    private void inspect(Review scan, CacheCommands flow, CacheAccess write) {
        Node lock = write.site().findAncestor(SynchronizedStmt.class).map(Node.class::cast).orElse(null);
        if (lock == null && CodeContexts.isUnderExplicitLock(write.site())) {
            lock = write.site().findAncestor(TryStmt.class).orElse(null);
        }
        MethodCallExpr fetch = lock == null ? null : expensive(scan, lock, write.site());
        if (fetch == null) {
            return;
        }
        boolean miss = false;
        for (CacheAccess read : flow.matching("get", "getIfPresent").toList()) {
            if (!read.sameEntry(write) || !Evidence.before(read.site(), write.site())) {
                continue;
            }
            if (Nodes.isInside(read.site(), lock) && Evidence.before(read.site(), fetch)
                    && guards(read.site(), fetch)) {
                return;
            }
            if (Evidence.before(read.site(), lock) && guards(read.site(), lock)) {
                miss = true;
            }
        }
        if (miss) {
            scan.report(write.site(), "Пока поток ждал блокировку, другой вызов мог заполнить тот же ключ."
                    + " Перед дорогой загрузкой повторите чтение под блокировкой");
        }
    }

    private MethodCallExpr expensive(Review scan, Node lock, MethodCallExpr write) {
        return lock.findFirst(MethodCallExpr.class, call -> (Evidence.before(call, write) || Nodes.isInside(call, write))
                && (CacheRepository.isRead(call) && CacheRepository.costly(scan, call)
                || HttpCalls.describeKnownClient(call).isPresent())).orElse(null);
    }

    private boolean guards(MethodCallExpr read, Node lock) {
        if (read.findAncestor(IfStmt.class).filter(test -> Nodes.isInside(read, test.getCondition())
                || read == test.getCondition()).isPresent()) {
            return true;
        }
        VariableDeclarator previous = Evidence.assigned(read).orElse(null);
        return previous != null && Evidence.method(read).filter(method -> method.findFirst(IfStmt.class,
                test -> (Nodes.isInside(lock, test) || Evidence.before(test, lock))
                        && test.getCondition().findFirst(NameExpr.class, name ->
                        LocalTypes.findDeclaration(name).orElse(null) == previous).isPresent()).isPresent()).isPresent();
    }
}

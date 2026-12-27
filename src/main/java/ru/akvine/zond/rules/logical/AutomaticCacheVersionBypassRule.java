package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.stmt.ReturnStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cache.CacheAccess;
import ru.akvine.zond.rules.support.cache.CacheKey;
import ru.akvine.zond.rules.support.cache.CacheOperations;
import ru.akvine.zond.rules.support.cache.VersionedCacheWrite;

@Component
public class AutomaticCacheVersionBypassRule extends EnterpriseRule {
    public AutomaticCacheVersionBypassRule() {
        super(RuleCodes.AUTOMATIC_CACHE_VERSION_BYPASS_RULE_CODE,
                "Автоматическое заполнение кеша может обойти проверку версии",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        for (VersionedCacheWrite update : VersionedCacheWrite.of(scan)) {
            CacheAccess write = update.write();
            if (write.name().isEmpty()) {
                continue;
            }
            CacheOperations cache = CacheOperations.of(scan);
            for (CacheOperations.Operation op : cache.of(update.commands().method())) {
                if (!op.active() || !op.resolved() || op.customKey() || op.conditional() || !op.unless().isEmpty()
                        || !op.names().contains(write.name()) || op.kind().equals(CacheOperations.EVICT)
                        || !op.manager().id().equals(cache.injection(Evidence.ref(write.owner())).id())) {
                    continue;
                }
                CacheKey key = CacheKey.of(op);
                if (key.bindings().size() != 1 || !key.shape().startsWith("arg(") || key.projected()) {
                    continue;
                }
                Parameter parameter = op.method().getParameter(key.bindings().getFirst().position());
                Expression manualKey = write.site().getArgument(0);
                if (LocalTypes.aliasRoot(manualKey).orElse(null) == parameter
                        && returnsCandidate(op, write.site().getArgument(1))) {
                    scan.report(op.annotation(), "В " + write.name() + " есть ручная проверка версии."
                            + " После возврата метод может записать отклонённое значение ещё раз через @" + op.kind());
                }
            }
        }
    }

    private boolean returnsCandidate(CacheOperations.Operation op, Expression candidate) {
        return op.method().findFirst(ReturnStmt.class, result -> !Nodes.isInNestedScope(result, op.method())
                && result.getExpression().filter(value -> CacheAccess.sameKey(value, candidate)).isPresent()).isPresent();
    }
}

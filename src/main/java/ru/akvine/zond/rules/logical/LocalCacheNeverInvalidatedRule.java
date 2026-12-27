package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import java.util.List;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cache.CacheAccess;
import ru.akvine.zond.rules.support.cache.CacheCommands;

@Component
public class LocalCacheNeverInvalidatedRule extends EnterpriseRule {
    public LocalCacheNeverInvalidatedRule() {
        super(RuleCodes.LOCAL_CACHE_NEVER_INVALIDATED_RULE_CODE,
                "Сброс в Redis может оставить старую запись в локальном кеше",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        List<CacheCommands> groups = CacheCommands.of(scan);
        for (CacheCommands reader : groups) {
            for (CacheAccess local : reader.matching("getIfPresent").toList()) {
                if (local.redis() || local.site().getArguments().size() != 1) {
                    continue;
                }
                reader.matching("get").filter(CacheAccess::redis)
                        .filter(remote -> Evidence.before(local.site(), remote.site()) && sameKey(local, remote))
                        .filter(remote -> reader.matching("put").anyMatch(fill -> local.sameEntry(fill)
                                && Evidence.before(remote.site(), fill.site()) && copied(remote, fill)))
                        .findFirst().ifPresent(remote -> checkWriters(scan, groups, local, remote));
            }
        }
    }

    private boolean sameKey(CacheAccess first, CacheAccess second) {
        return second.site().getArguments().size() == 1
                && CacheAccess.sameKey(first.site().getArgument(0), second.site().getArgument(0));
    }

    private boolean copied(CacheAccess remote, CacheAccess local) {
        VariableDeclarator loaded = Evidence.assigned(remote.site()).orElse(null);
        return loaded != null && local.site().getArguments().size() == 2
                && LocalTypes.aliasRoot(local.site().getArgument(1)).orElse(null) == loaded;
    }

    private void checkWriters(Review scan, List<CacheCommands> groups, CacheAccess local, CacheAccess remote) {
        for (CacheCommands writer : groups) {
            writer.matching("delete", "unlink").filter(remote::sameStore)
                    .filter(drop -> sameContract(remote, drop))
                    .filter(drop -> writer.matching("invalidate", "invalidateAll", "put", "clear").noneMatch(touch ->
                            local.sameStore(touch) && (touch.site().getArguments().isEmpty()
                                    || CacheAccess.sameKey(drop.site().getArgument(0), touch.site().getArgument(0)))))
                    .filter(drop -> Evidence.inside(writer.method()).noneMatch(call ->
                            Evidence.named(call, "publishEvent", "convertAndSend", "publish")))
                    .forEach(drop -> scan.report(drop.site(), "После удаления общего ключа "
                            + "чтение в " + Evidence.method(local.site()).orElseThrow().getNameAsString()
                            + " сначала проверяет локальную копию. Проверьте её сброс и доставку события всем экземплярам"));
        }
    }

    private boolean sameContract(CacheAccess read, CacheAccess drop) {
        if (drop.site().getArguments().size() != 1) {
            return false;
        }
        Expression a = read.site().getArgument(0);
        Expression b = drop.site().getArgument(0);
        return CacheAccess.sameKey(a, b) || LocalTypes.aliasRoot(a).orElse(null) instanceof Parameter left
                && LocalTypes.aliasRoot(b).orElse(null) instanceof Parameter right
                && left.getNameAsString().equals(right.getNameAsString()) && left.getType().equals(right.getType());
    }
}

package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.List;
import java.util.Locale;
import java.util.Set;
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
import ru.akvine.zond.rules.support.cache.CacheOperations;
import ru.akvine.zond.rules.support.cache.CacheWork;

@Component
public class CachedPerCallCheckRule extends EnterpriseRule {
    public CachedPerCallCheckRule() {
        super(RuleCodes.CACHED_PER_CALL_CHECK_RULE_CODE,
                "При попадании в кеш пропускается проверка из тела метода",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    private static final Set<String> GUARDS = Set.of("checkAccess", "requireAccess", "verifyAccess",
            "assertAccess", "checkPermission", "requirePermission", "verifyPermission", "assertPermission",
            "checkCanRead", "assertCanRead", "requireCanRead", "checkEntitlement", "requireEntitlement");
    private static final Pattern POLICY = Pattern.compile(".*(permission|access|authoriz|authoris|policy|entitlement).*");

    @Override
    public void inspect(Review scan) {
        for (CacheOperations.Operation op : CacheOperations.of(scan).all()) {
            if (!op.active() || !op.kind().equals(CacheOperations.READ) || op.conditional()) {
                continue;
            }
            CacheWork.calls(scan, op.method()).stream().filter(this::guard).findFirst().ifPresent(call -> {
                List<Violation.Step> path = scan.explainPaths() ? List.of(
                        scan.step(op.annotation(), "Попадание в кеш", 0),
                        scan.step(call, "Проверка внутри пропускаемого метода", 0)) : List.of();
                scan.report(op.annotation(), "Вызов " + call.getNameAsString()
                        + " выполняется только при загрузке. Если проверка обязательна при каждом вызове,"
                        + " перенесите её перед обращением к кешируемому бину", path);
            });
        }
    }

    private boolean guard(MethodCallExpr call) {
        if (!GUARDS.contains(call.getNameAsString())) {
            return false;
        }
        String type = Evidence.receiverType(call);
        if (type.equals("FileSystemProvider") || type.equals("SecurityManager")) {
            return false;
        }
        String name = Evidence.receiver(call) + type;
        return POLICY.matcher(name.toLowerCase(Locale.ROOT)).matches();
    }
}

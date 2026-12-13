package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.stmt.IfStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class BalanceCheckOutsideAtomicUpdateRule extends EnterpriseRule {
    public BalanceCheckOutsideAtomicUpdateRule() {
        super(RuleCodes.BALANCE_CHECK_OUTSIDE_ATOMIC_UPDATE_RULE_CODE,
                "Баланс проверяется и списывается раздельно без видимой защиты от конкурентного изменения",
                ErrorLevel.CRITICAL, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("setBalance").filter(c -> c.getArguments().size() == 1 && c.getScope().isPresent()
                && !CodeContexts.isUnderExplicitLock(c) && !CodeContexts.isDeferred(c))
                .filter(c -> inside(c.getArgument(0)).anyMatch(v -> named(v, "subtract")))
                .forEach(c -> c.findAncestor(IfStmt.class).filter(test -> inside(test.getCondition())
                        .anyMatch(read -> named(read, "getBalance") && sameReceiver(c, read)))
                        .flatMap(test -> scan.classes().find(receiverType(c))).filter(e -> Annotations.has(e, "Entity")
                                && e.getFields().stream().noneMatch(f -> Annotations.has(f, "Version")))
                        .filter(e -> method(c).filter(m -> m.isSynchronized() || inside(m).anyMatch(read ->
                                named(read, "lock", "findForUpdate") || target(scan, read)
                                        .filter(t -> Annotations.has(t, "Lock")).isPresent())).isEmpty())
                        .ifPresent(e -> scan.report(c, "Проверьте версию счёта либо выполняйте условное списание одним UPDATE")));
    }
}

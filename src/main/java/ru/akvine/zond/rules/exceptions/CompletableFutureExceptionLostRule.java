package ru.akvine.zond.rules.exceptions;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class CompletableFutureExceptionLostRule extends EnterpriseRule {
    public CompletableFutureExceptionLostRule() {
        super(RuleCodes.COMPLETABLE_FUTURE_EXCEPTION_LOST_RULE_CODE,
                "Ожидание исходного CompletableFuture не передаёт ошибку отброшенного этапа",
                ErrorLevel.MAJOR, ErrorType.EXCEPTION, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("thenApply", "thenApplyAsync", "thenAccept", "thenAcceptAsync", "thenRun", "thenCompose")
                .filter(Evidence::discarded).filter(c -> receiverType(c).equals("CompletableFuture"))
                .forEach(c -> method(c).stream().flatMap(Evidence::inside)
                        .filter(next -> named(next, "get", "join") && before(c, next)
                                && sameReceiver(c, next)).findFirst()
                        .ifPresent(next -> scan.report(c, "Ожидайте результат " + c.getNameAsString() + " вместо " + receiver(c))));
    }
}

package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.LambdaExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Review;

import java.util.regex.Pattern;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class OutboxWithoutPublishConfirmationRule extends EnterpriseRule {
    private static final Pattern OUTBOX = Pattern.compile("(?i).*outbox.*");

    public OutboxWithoutPublishConfirmationRule() {
        super(RuleCodes.OUTBOX_WITHOUT_PUBLISH_CONFIRMATION_RULE_CODE,
                "Запись outbox помечена отправленной до подтверждения Kafka",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("send", "sendDefault").filter(Messaging::isKafkaSend).forEach(send ->
                method(send).stream().flatMap(Evidence::inside).filter(mark -> named(mark, "markSent", "markAsSent", "markPublished",
                        "markAsPublished", "setSent", "setPublished", "delete", "deleteById"))
                        .filter(mark -> OUTBOX.matcher((receiver(mark) + receiverType(mark))).matches()
                                && before(send, mark) && !waited(send, mark) && !CodeContexts.isDeferred(mark)
                                && mark.findAncestor(LambdaExpr.class).isEmpty())
                        .filter(mark -> !named(mark, "setSent", "setPublished") || !mark.getArguments().isEmpty()
                                && "true".equals(literal(mark.getArgument(0))))
                        .findFirst().ifPresent(mark -> scan.report(mark, "Сначала дождитесь успешного результата " + receiver(send) + ".send")));
    }
}

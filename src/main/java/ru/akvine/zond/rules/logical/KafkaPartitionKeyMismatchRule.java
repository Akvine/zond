package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Review;

import java.util.HashMap;
import java.util.Map;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class KafkaPartitionKeyMismatchRule extends EnterpriseRule {
    public KafkaPartitionKeyMismatchRule() {
        super(RuleCodes.KAFKA_PARTITION_KEY_MISMATCH_RULE_CODE,
                "Для одного объекта и топика Kafka выбраны разные ключи партиционирования",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods()
                .filter(m -> m.getBody().isPresent())
                .forEach(
                        m -> {
                            Map<String, MethodCallExpr> sent = new HashMap<>();
                            inside(m)
                                    .filter(
                                            c ->
                                                    named(c, "send")
                                                            && c.getArguments().size() == 3
                                                            && Messaging.isKafkaSend(c)
                                                            && c.getArgument(0)
                                                                    .isStringLiteralExpr()
                                                            && c.getArgument(2).isNameExpr())
                                    .forEach(
                                            c -> {
                                                String key =
                                                        receiver(c)
                                                                + "/"
                                                                + literal(c.getArgument(0))
                                                                + "/"
                                                                + ref(c.getArgument(2));
                                                MethodCallExpr first = sent.putIfAbsent(key, c);
                                                if (first != null
                                                        && !Branches.areExclusive(first, c)
                                                        && same(
                                                                first.getArgument(2),
                                                                c.getArgument(2))
                                                        && !first.getArgument(1)
                                                                .equals(c.getArgument(1))) {
                                                    scan.report(
                                                            c,
                                                            "Ключи "
                                                                    + first.getArgument(1)
                                                                    + " и "
                                                                    + c.getArgument(1)
                                                                    + " могут направить события в разные партиции");
                                                }
                                            });
                        });
    }
}

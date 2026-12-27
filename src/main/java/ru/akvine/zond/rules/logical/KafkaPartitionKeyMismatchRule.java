package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.messaging.KafkaPublishing;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Component
public class KafkaPartitionKeyMismatchRule extends EnterpriseRule {
    public KafkaPartitionKeyMismatchRule() {
        super(RuleCodes.KAFKA_PARTITION_KEY_MISMATCH_RULE_CODE,
                "Для одного объекта и топика Kafka выбраны разные ключи партиционирования",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    public record Send(MethodCallExpr call, MethodDeclaration method, Node frame, String topic, Expression key) {
    }

    @Override
    public void inspect(Review scan) {
        Map<Node, List<Send>> sent = new IdentityHashMap<>();
        scan.calls("send").filter(KafkaPublishing::sends).filter(call -> !TestClasses.isInside(call))
                .forEach(call -> check(scan, call, sent));
    }

    private void check(Review scan, MethodCallExpr call, Map<Node, List<Send>> sent) {
        MethodDeclaration method = Evidence.method(call).orElse(null);
        if (method == null || ConstantValues.isUnreachable(call, method)) {
            return;
        }
        List<Expression> parts = parts(call);
        if (parts.size() != 3) {
            return;
        }
        Node event = LocalTypes.aliasRoot(parts.get(2)).orElse(null);
        if (event == null || ConstantValues.isReassigned(event)) {
            return;
        }
        String topic = AnnotationValues.text(parts.getFirst(), scan.classes()).orElse("");
        if (topic.isEmpty() || topic.contains("${") || topic.contains("#{")) {
            return;
        }
        Node frame = call.findAncestor(LambdaExpr.class).orElse(null);
        Expression key = LocalTypes.initialExpression(parts.get(1));
        List<Send> previous = sent.computeIfAbsent(event, ignored -> new ArrayList<>());
        for (Send prior : previous) {
            if (prior.method() == method && prior.frame() == frame && prior.topic().equals(topic)
                    && sameProducer(prior.call(), call) && !Branches.areExclusive(prior.call(), call)
                    && !equivalent(prior.key(), key)) {
                scan.report(call, "Разные ключи у двух отправок одного объекта могут направить события в разные партиции");
                break;
            }
        }
        previous.add(new Send(call, method, frame, topic, key));
    }

    private List<Expression> parts(MethodCallExpr call) {
        if (call.getArguments().size() == 3) {
            return call.getArguments();
        }
        if (!call.getArguments().isEmpty() && LocalTypes.initialExpression(call.getArgument(0)) instanceof ObjectCreationExpr record
                && "ProducerRecord".equals(record.getType().getNameAsString())
                && LibraryTypes.compatible(record, "ProducerRecord", "org.apache.kafka.clients.producer.ProducerRecord")
                && record.getArguments().size() == 3) {
            return record.getArguments();
        }
        return List.of();
    }

    private boolean sameProducer(MethodCallExpr first, MethodCallExpr current) {
        Node producer = first.getScope().flatMap(LocalTypes::aliasRoot).orElse(null);
        if (producer == null) {
            return Evidence.sameReceiver(first, current);
        }
        return !ConstantValues.isReassigned(producer)
                && current.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == producer;
    }

    private boolean equivalent(Expression first, Expression second) {
        if (Evidence.same(first, second)) {
            return true;
        }
        Object value = ConstantValues.evaluate(first).orElse(null);
        return value != null && Objects.equals(value, ConstantValues.evaluate(second).orElse(null));
    }
}

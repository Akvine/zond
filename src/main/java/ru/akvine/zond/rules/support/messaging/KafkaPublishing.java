package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TransactionFacts;

import java.util.Set;

public final class KafkaPublishing {
    private static final String APACHE = "org.apache.kafka.clients.producer.";

    private KafkaPublishing() {
    }

    public static boolean producer(Expression scope) {
        String name = LocalTypes.typeOf(scope).orElse("");
        return "KafkaProducer".equals(name) && LibraryTypes.compatible(scope, name, APACHE + name)
                || "Producer".equals(name) && LibraryTypes.isType(scope, APACHE + name);
    }

    public static boolean compatible(Expression scope) {
        String type = LocalTypes.typeOf(scope).orElse("");
        return switch (type) {
            case "KafkaTemplate", "KafkaOperations" ->
                    LibraryTypes.compatible(scope, type, "org.springframework.kafka.core." + type);
            case "ReplyingKafkaTemplate" ->
                    LibraryTypes.compatible(scope, type, "org.springframework.kafka.requestreply." + type);
            case "KafkaProducer", "Producer" -> producer(scope);
            default -> true;
        };
    }

    public static boolean callback(MethodCallExpr send) {
        return send.getArguments().size() == 2 && send.getScope().filter(KafkaPublishing::producer).isPresent()
                && !Nodes.unwrap(send.getArgument(1)).isNullLiteralExpr();
    }

    public static boolean transactional(MethodCallExpr send) {
        if (transaction(send) != null) {
            return true;
        }
        MethodDeclaration method = Evidence.method(send).orElse(null);
        if (method == null) {
            return false;
        }
        if (send.getScope().filter(KafkaPublishing::producer).isPresent()) {
            return Evidence.inside(method).anyMatch(begin -> Evidence.named(begin, "beginTransaction")
                    && Evidence.sameReceiver(begin, send) && Evidence.before(begin, send)
                    && !Branches.isConditionalBefore(begin, send)
                    && Evidence.inside(method).noneMatch(end -> Evidence.named(end, "abortTransaction", "commitTransaction")
                            && Evidence.sameReceiver(begin, end) && Evidence.between(begin, end, send)));
        }
        return "kafkaTransactionManager".equals(TransactionFacts.namedManager(method));
    }

    public static MethodCallExpr transaction(MethodCallExpr send) {
        LambdaExpr callback = send.findAncestor(LambdaExpr.class).orElse(null);
        if (callback == null || callback.getParameters().size() != 1
                || !(callback.getParentNode().orElse(null) instanceof MethodCallExpr transaction)
                || !Evidence.named(transaction, "executeInTransaction")
                || !template(transaction)) {
            return null;
        }
        Node scope = send.getScope().flatMap(LocalTypes::aliasRoot).orElse(null);
        return scope == callback.getParameter(0) || Evidence.sameReceiver(send, transaction) ? transaction : null;
    }

    public static boolean template(MethodCallExpr call) {
        return call.getScope().filter(KafkaPublishing::compatible)
                .filter(scope -> LocalTypes.isAnyOf(scope, Set.of("KafkaTemplate", "KafkaOperations"),
                        () -> Evidence.receiver(call).toLowerCase(java.util.Locale.ROOT).contains("kafkatemplate")))
                .isPresent();
    }

    public static boolean sends(MethodCallExpr send) {
        return Messaging.isKafkaSend(send) || Evidence.named(send, "send", "sendDefault") && transaction(send) != null;
    }
}

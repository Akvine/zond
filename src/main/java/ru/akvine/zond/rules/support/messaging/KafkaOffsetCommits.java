package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;
import java.util.Set;

public final class KafkaOffsetCommits {
    private static final String CLIENTS = "org.apache.kafka.clients.";
    private static final Set<String> PROCESS = Set.of("process", "handle", "accept", "consume", "apply",
            "processRecord", "handleRecord", "processEvent", "handleEvent", "persist", "store", "dispatch");
    private static final Set<String> READS = Set.of("get", "getOrDefault", "isEmpty", "size", "containsKey");
    private final Review scan;
    private final MethodCallExpr commit;
    private final MethodDeclaration method;

    private KafkaOffsetCommits(Review scan, MethodCallExpr commit, MethodDeclaration method) {
        this.scan = scan;
        this.commit = commit;
        this.method = method;
    }

    public static void inspect(Review scan) {
        scan.calls("commitSync", "commitAsync", "sendOffsetsToTransaction")
                .filter(call -> !call.getArguments().isEmpty() && isKafkaCommit(call))
                .filter(call -> !TestClasses.isInside(call) && !CodeContexts.isInCatch(call))
                .forEach(call -> Evidence.method(call).filter(method -> !Nodes.isInNestedScope(call, method)
                                && !ConstantValues.isUnreachable(call, method))
                        .ifPresent(method -> new KafkaOffsetCommits(scan, call, method).check()));
    }

    private static boolean isKafkaCommit(MethodCallExpr call) {
        String name = Evidence.receiverType(call);
        Expression scope = call.getScope().orElse(null);
        if (scope == null) {
            return false;
        }
        if (Evidence.named(call, "sendOffsetsToTransaction")) {
            return Set.of("Producer", "KafkaProducer").contains(name)
                    && LibraryTypes.compatible(scope, name, CLIENTS + "producer." + name)
                    || Set.of("KafkaOperations", "KafkaTemplate").contains(name)
                    && LibraryTypes.compatible(scope, name, "org.springframework.kafka.core." + name);
        }
        return Set.of("Consumer", "KafkaConsumer").contains(name)
                && LibraryTypes.compatible(scope, name, CLIENTS + "consumer." + name);
    }

    private void check() {
        Expression argument = Nodes.unwrap(commit.getArgument(0));
        Expression value = LocalTypes.initialExpression(argument);
        if (value instanceof MethodCallExpr map && Evidence.named(map, "of", "singletonMap")
                && Set.of("Map", "Collections", "java.util.Map", "java.util.Collections").contains(Evidence.receiver(map))) {
            for (int i = 1; i < map.getArguments().size(); i += 2) {
                entry(map.getArgument(i - 1), map.getArgument(i), commit);
            }
            return;
        }
        Node owner = LocalTypes.aliasRoot(argument).orElse(null);
        if (!(owner instanceof VariableDeclarator variable) || !Nodes.isInside(variable, method)
                || ConstantValues.isReassigned(variable)) {
            return;
        }
        List<MethodCallExpr> updates = Evidence.inside(method)
                .filter(call -> Evidence.before(call, commit) && !Nodes.isInNestedScope(call, method)
                        && call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == owner
                        && !READS.contains(call.getNameAsString()) && !ConstantValues.isUnreachable(call, method))
                .toList();
        if (!updates.isEmpty()) {
            MethodCallExpr last = updates.getLast();
            if (Evidence.named(last, "put") && last.getArguments().size() == 2 && !CodeContexts.isInCatch(last)) {
                entry(last.getArgument(0), last.getArgument(1), last);
            }
        }
    }

    private void entry(Expression key, Expression value, Node site) {
        if (!(LocalTypes.initialExpression(value) instanceof ObjectCreationExpr metadata)
                || !metadata.getType().getNameAsString().equals("OffsetAndMetadata")
                || !LibraryTypes.compatible(metadata, "OffsetAndMetadata", CLIENTS + "consumer.OffsetAndMetadata")
                || metadata.getArguments().isEmpty()
                || !(LocalTypes.initialExpression(metadata.getArgument(0)) instanceof MethodCallExpr offset)
                || !Evidence.named(offset, "offset") || !offset.getArguments().isEmpty()
                || !Evidence.receiverType(offset).equals("ConsumerRecord")) {
            return;
        }
        Expression scope = offset.getScope().orElse(null);
        if (scope == null || !LibraryTypes.compatible(scope, "ConsumerRecord", CLIENTS + "consumer.ConsumerRecord")) {
            return;
        }
        Node record = LocalTypes.aliasRoot(scope).orElse(null);
        if (record == null || ConstantValues.isReassigned(record) || !samePartition(LocalTypes.initialExpression(key), record)
                || !processed(record, site)) {
            return;
        }
        scan.report(offset, "После обработки " + Evidence.receiver(offset) + " сохраните позицию следующей "
                + "записи этой партиции. Текущая позиция приведёт к повторной доставке при возобновлении");
    }

    private boolean processed(Node record, Node site) {
        return Evidence.inside(method).filter(action -> Evidence.before(action, site)
                        && !Nodes.isInNestedScope(action, method) && !Branches.isConditionalBefore(action, site)
                        && !CodeContexts.isDeferred(action) && !ConstantValues.isUnreachable(action, method))
                .filter(action -> PROCESS.contains(action.getNameAsString()) || Evidence.writes(action)
                        || Messaging.describeSend(action).isPresent())
                .anyMatch(action -> action.getArguments().stream().anyMatch(arg -> arg.findAll(NameExpr.class)
                        .stream().anyMatch(reference -> LocalTypes.aliasRoot(reference).orElse(null) == record)));
    }

    private boolean samePartition(Expression expression, Node record) {
        return expression instanceof ObjectCreationExpr key && key.getType().getNameAsString().equals("TopicPartition")
                && LibraryTypes.compatible(key, "TopicPartition", "org.apache.kafka.common.TopicPartition")
                && key.getArguments().size() == 2 && field(LocalTypes.initialExpression(key.getArgument(0)), record, "topic")
                && field(LocalTypes.initialExpression(key.getArgument(1)), record, "partition");
    }

    private boolean field(Expression value, Node record, String name) {
        return value instanceof MethodCallExpr field && Evidence.named(field, name) && field.getArguments().isEmpty()
                && field.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == record;
    }
}

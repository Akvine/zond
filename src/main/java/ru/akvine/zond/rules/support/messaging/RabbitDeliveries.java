package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.MethodIR;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Решения о доставке привязаны к каналу, тегу и достижимому пути конкретного слушателя. */
public final class RabbitDeliveries {
    public enum Kind {
        REQUEUE, REPEATED, WRONG_CHANNEL, CONTAINER
    }

    public record Finding(Node operation, Node first, String detail) {
        public void report(Review scan) {
            if (first instanceof MethodDeclaration listener && scan.explainPaths()) {
                scan.report(operation, detail, List.of(
                        scan.step(first, "Слушатель " + listener.getNameAsString(), 0),
                        scan.step(operation, "Запрос немедленной повторной доставки", 0)));
            } else if (first != null && scan.explainPaths()) {
                scan.report(operation, detail, List.of(
                        scan.step(first, "Первая обработка тега доставки", 0),
                        scan.step(operation, "Повторная обработка тега на том же канале", 0)));
            } else {
                scan.reportAt(operation, detail);
            }
        }
    }

    private static final String CHANNEL = "com.rabbitmq.client.Channel";
    private static final Set<String> RESPONSES = Set.of("basicAck", "basicNack", "basicReject");
    private final Map<Kind, List<Finding>> findings = new EnumMap<>(Kind.class);
    private final Set<Node> requeues = Collections.newSetFromMap(new IdentityHashMap<>());

    private RabbitDeliveries(Review scan) {
        scan.methods().filter(Messaging::isRabbitListener)
                .filter(method -> method.getBody().isPresent() && !TestClasses.isInside(method))
                .forEach(listener -> inspectListener(scan, listener));
        requeues.clear();
    }

    public static void inspect(Review scan, Kind kind) {
        RabbitDeliveries decisions = scan.context().indexes().module(RabbitDeliveries.class,
                () -> new RabbitDeliveries(scan));
        for (Finding finding : decisions.findings.getOrDefault(kind, List.of())) {
            finding.report(scan);
        }
    }

    private void inspectListener(Review scan, MethodDeclaration listener) {
        ListenerPolicy policy = ListenerPolicy.of(scan.context());
        String mode = policy.rabbitMode(listener);
        if (!mode.equals("NONE")) {
            for (RabbitFailures.Requeue decision : RabbitFailures.decisions(listener)) {
                if (!decision.bounded() && !policy.interceptsRequeue(listener) && requeues.add(decision.site())) {
                    add(Kind.REQUEUE, decision.site(), listener, "В обработке " + listener.getNameAsString()
                            + " исключение ImmediateRequeueAmqpException запрашивает повторную "
                            + "доставку даже при defaultRequeueRejected=false. Проверьте предел и задержку повторов");
                }
            }
        }
        Parameter channel = listener.getParameters().stream().filter(parameter ->
                LocalTypes.typeName(parameter.getType()).equals("Channel")
                        && (LibraryTypes.isType(parameter.getType(), CHANNEL)
                        || unqualifiedChannel(parameter))).findFirst().orElse(null);
        if (channel == null) {
            return;
        }
        BlockStmt body = listener.getBody().orElseThrow();
        List<MethodCallExpr> responses = new ArrayList<>();
        boolean reportedMode = false;
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            if (Nodes.isInNestedScope(call, body) || ConstantValues.isUnreachable(call, listener)) {
                continue;
            }
            if (!RESPONSES.contains(call.getNameAsString())) {
                helper(scan, call, channel);
                continue;
            }
            if (call.getScope().isEmpty() || call.getArguments().size() < 2) {
                continue;
            }
            Expression receiver = call.getScope().get();
            if (LocalTypes.aliasRoot(receiver).orElse(null) != channel) {
                if (differentChannel(receiver, channel)) {
                    add(Kind.WRONG_CHANNEL, call, null, "Новый канал не владеет тегом исходной доставки. "
                            + "Подтвердите сообщение на канале, переданном слушателю");
                }
                continue;
            }
            if (!reportedMode && (mode.equals("AUTO") || mode.equals("NONE"))) {
                reportedMode = true;
                add(Kind.CONTAINER, call, null, "Слушатель использует " + mode + " вместе с " + call.getNameAsString()
                        + "(). Проверьте владельца подтверждения и режим MANUAL");
            }
            requeue(call);
            duplicate(body, responses, call);
            responses.add(call);
        }
    }

    private boolean unqualifiedChannel(Parameter parameter) {
        return parameter.getTypeAsString().equals("Channel")
                && parameter.findCompilationUnit().filter(unit -> unit.getImports().stream()
                        .noneMatch(item -> item.getNameAsString().endsWith(".Channel")))
                .filter(unit -> unit.findFirst(TypeDeclaration.class,
                        declaration -> declaration.getNameAsString().equals("Channel")).isEmpty()).isPresent();
    }

    private void helper(Review scan, MethodCallExpr site, Parameter channel) {
        for (int i = 0; i < site.getArguments().size(); i++) {
            if (LocalTypes.aliasRoot(site.getArgument(i)).orElse(null) != channel || RabbitRequeue.limited(site)) {
                continue;
            }
            MethodDeclaration delegate = Evidence.target(scan, site).orElse(null);
            if (delegate == null || i >= delegate.getParameters().size() || delegate.getBody().isEmpty()) {
                continue;
            }
            Parameter forwarded = delegate.getParameter(i);
            for (MethodCallExpr answer : delegate.getBody().get().findAll(MethodCallExpr.class)) {
                if (answer.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == forwarded
                        && !Nodes.isInNestedScope(answer, delegate) && !ConstantValues.isUnreachable(answer, delegate)) {
                    requeue(answer);
                }
            }
        }
    }

    private void requeue(MethodCallExpr call) {
        if (RabbitRequeue.requestsRequeue(call) && !RabbitRequeue.limited(call) && requeues.add(call)) {
            add(Kind.REQUEUE, call, null, "При постоянной ошибке брокер может немедленно вернуть сообщение. "
                    + "Ограничьте повторную доставку и задайте обработку неисправимых сообщений");
        }
    }

    private boolean differentChannel(Expression receiver, Parameter channel) {
        Expression initial = LocalTypes.initialExpression(receiver);
        if (!(initial instanceof MethodCallExpr create) || !Evidence.named(create, "createChannel")
                || create.getScope().isEmpty()) {
            return false;
        }
        Expression owner = LocalTypes.initialExpression(create.getScope().get());
        if (owner instanceof MethodCallExpr connection && Evidence.named(connection, "getConnection")) {
            return connection.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == channel;
        }
        return LibraryTypes.isType(owner, "com.rabbitmq.client.Connection");
    }

    private void duplicate(BlockStmt body, List<MethodCallExpr> earlier, MethodCallExpr next) {
        for (int i = earlier.size() - 1; i >= 0; i--) {
            MethodCallExpr first = earlier.get(i);
            if (!Evidence.before(first, next) || !sameTag(first.getArgument(0), next.getArgument(0))) {
                continue;
            }
            if (MethodIR.of(body).visitsInOrder(first, next)) {
                add(Kind.REPEATED, next, first, "Один deliveryTag уже использован для " + first.getNameAsString()
                        + "(). Повторное подтверждение или отказ может закрыть канал");
                return;
            }
        }
    }

    private boolean sameTag(Expression first, Expression second) {
        Node root = LocalTypes.aliasRoot(first).orElse(null);
        if (root != null) {
            return root == LocalTypes.aliasRoot(second).orElse(null) && !ConstantValues.isReassigned(root);
        }
        Object value = ConstantValues.evaluate(first).orElse(null);
        return value != null && ConstantValues.evaluate(second).filter(value::equals).isPresent()
                || first instanceof MethodCallExpr read && Evidence.named(read, "getDeliveryTag")
                && first.equals(second);
    }

    private void add(Kind kind, Node operation, Node first, String detail) {
        findings.computeIfAbsent(kind, key -> new ArrayList<>()).add(new Finding(operation, first, detail));
    }
}

package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ThrowStmt;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.SpringConditions;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/** Выбирает локальную политику слушателя перед общей политикой подходящей фабрики. */
public final class ListenerPolicy {
    private static final String RABBIT = "spring.rabbitmq.listener.";
    private static final Set<String> KAFKA_RETRY = Set.of("RetryableTopic");
    private static final Set<String> REJECT = Set.of(
            "AmqpRejectAndDontRequeueException", "ImmediateAcknowledgeAmqpException");
    private final SpringConditions environment;
    private final ListenerBeans beans;

    public static ListenerPolicy of(ScanContext context) {
        return context.indexes().module(ListenerPolicy.class, () -> new ListenerPolicy(context));
    }

    private ListenerPolicy(ScanContext context) {
        environment = SpringConditions.of(context);
        beans = new ListenerBeans(context, environment);
    }

    public boolean missing(MethodDeclaration method, boolean rabbit) {
        if (environment.match(method) == SpringConditions.Match.NO
                || Messaging.ownerOf(method).filter(type -> environment.match(type) == SpringConditions.Match.NO).isPresent()) {
            return false;
        }
        String type = rabbit ? "RabbitListener" : "KafkaListener";
        AnnotationExpr listener = Annotations.find(method, type)
                .or(() -> Messaging.ownerOf(method).flatMap(owner -> Annotations.find(owner, type))).orElse(null);
        if (listener == null || configured(listener, "errorHandler")) {
            return false;
        }
        String factory = member(listener, "containerFactory");
        if (factory == null) {
            return false;
        }
        if (rabbit) {
            String mode = mode(method, listener);
            if (mode.equals("NONE") || rabbitResponse(method, mode) || routed(method, listener)
                    || !RabbitFailures.decisions(method).isEmpty()) {
                return false;
            }
            if (defaultFactory(factory) && beans.rabbitFactories(method, factory).isEmpty() && rabbitSettings()) {
                return false;
            }
        } else if (Annotations.findEffective(method, KAFKA_RETRY).isPresent()
                || Messaging.ownerOf(method).flatMap(owner -> Annotations.findEffective(owner, KAFKA_RETRY)).isPresent()) {
            return false;
        }
        return !beans.covers(method, factory, rabbit);
    }

    public boolean interceptsRequeue(MethodDeclaration listener) {
        return rabbitAnnotation(listener).map(value -> member(value, "containerFactory"))
                .filter(name -> beans.interceptsRequeue(listener, name)).isPresent();
    }

    private Optional<AnnotationExpr> rabbitAnnotation(MethodDeclaration listener) {
        return Annotations.find(listener, "RabbitListener")
                .or(() -> Messaging.ownerOf(listener).flatMap(owner -> Annotations.find(owner, "RabbitListener")));
    }

    public String rabbitMode(MethodDeclaration listener) {
        return rabbitAnnotation(listener).map(annotation -> mode(listener, annotation)).orElse("");
    }

    private String mode(MethodDeclaration listener, AnnotationExpr annotation) {
        String explicit = member(annotation, "ackMode");
        if (explicit == null) {
            return "";
        }
        if (!explicit.isBlank()) {
            return explicit.strip().toUpperCase(Locale.ROOT);
        }
        String factory = member(annotation, "containerFactory");
        if (factory == null) {
            return "";
        }
        List<MethodDeclaration> factories = beans.rabbitFactories(listener, factory);
        if (!factories.isEmpty()) {
            return factories.size() == 1 ? beans.rabbitMode(factories.get(0)) : "";
        }
        if (!defaultFactory(factory)) {
            return "";
        }
        return rabbitPrefix().flatMap(prefix -> environment.setting(prefix + "acknowledge-mode"))
                .map(value -> value.strip().toUpperCase(Locale.ROOT)).orElse("");
    }

    private boolean defaultFactory(String factory) {
        return factory.isBlank() || factory.equals("rabbitListenerContainerFactory");
    }

    private Optional<String> rabbitPrefix() {
        String type = environment.setting(RABBIT + "type").orElse("simple").strip().toLowerCase(Locale.ROOT);
        return type.equals("simple") || type.equals("direct") ? Optional.of(RABBIT + type + ".") : Optional.empty();
    }

    private boolean rabbitSettings() {
        return rabbitPrefix().filter(prefix ->
                environment.setting(prefix + "default-requeue-rejected").filter("false"::equalsIgnoreCase).isPresent()
                        || environment.setting(prefix + "retry.enabled").filter("true"::equalsIgnoreCase).isPresent())
                .isPresent();
    }

    private boolean delegatesChannel(MethodDeclaration listener, MethodCallExpr call) {
        return call.getArguments().stream().anyMatch(value -> LocalTypes.aliasRoot(value)
                .filter(Parameter.class::isInstance).map(Parameter.class::cast)
                .filter(parameter -> listener.getParameters().contains(parameter)
                        && LocalTypes.typeName(parameter.getType()).equals("Channel")).isPresent());
    }

    private boolean rabbitResponse(MethodDeclaration listener, String mode) {
        if (mode.equals("MANUAL") && listener.findFirst(MethodCallExpr.class, call ->
                !Nodes.isInNestedScope(call, listener) && !ConstantValues.isUnreachable(call, listener)
                        && (Evidence.named(call, "basicAck", "basicReject", "basicNack")
                        || delegatesChannel(listener, call))).isPresent()) {
            return true;
        }
        return listener.findFirst(ThrowStmt.class, statement -> statement.getExpression().isObjectCreationExpr()
                && REJECT.contains(statement.getExpression().asObjectCreationExpr().getType().getNameAsString())
                && !Nodes.isInNestedScope(statement, listener) && !ConstantValues.isUnreachable(statement, listener)).isPresent()
                || listener.findFirst(MethodCallExpr.class, call -> Evidence.named(call, "basicReject", "basicNack", "basicAck")
                && !Nodes.isInNestedScope(call, listener) && !ConstantValues.isUnreachable(call, listener)
                && call.getScope().flatMap(LocalTypes::aliasRoot).filter(Parameter.class::isInstance)
                .map(Parameter.class::cast).filter(channel -> LocalTypes.typeName(channel.getType()).equals("Channel")).isPresent())
                .isPresent();
    }

    private boolean routed(MethodDeclaration listener, AnnotationExpr annotation) {
        List<Expression> queues = AnnotationValues.expressions(annotation, Set.of("queues", "value"));
        if (!queues.isEmpty()) {
            for (Expression expression : queues) {
                String name = ConstantValues.evaluate(expression).map(Object::toString).map(this::resolve).orElse("");
                if (name.isBlank() || !beans.queue(listener, name)) {
                    return false;
                }
            }
            return true;
        }
        List<Expression> declarations = AnnotationValues.expressions(annotation, Set.of("bindings", "queuesToDeclare"));
        return !declarations.isEmpty() && declarations.stream().allMatch(queue -> queue.findFirst(AnnotationExpr.class,
                value -> value.getName().getIdentifier().equals("Argument")
                        && "x-dead-letter-exchange".equals(member(value, "name"))).isPresent());
    }

    private boolean configured(AnnotationExpr listener, String name) {
        String handler = member(listener, name);
        return handler == null || !handler.isBlank();
    }

    private String member(AnnotationExpr annotation, String name) {
        Expression value = Queries.member(annotation, name).orElse(null);
        return value == null ? "" : ConstantValues.evaluate(value).map(Object::toString).map(this::resolve).orElse(null);
    }

    private String resolve(String raw) {
        if (!raw.startsWith("${") || !raw.endsWith("}")) {
            return raw;
        }
        String[] parts = raw.substring(2, raw.length() - 1).split(":", 2);
        return environment.setting(parts[0]).orElse(parts.length > 1 ? parts[1] : null);
    }
}

package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Покрытие обработчиком определяется бином конкретной фабрики, очереди или подходящим обработчиком по умолчанию. */
public final class ListenerBeans {
    private static final String DEFAULT_RABBIT = "rabbitListenerContainerFactory";
    private static final String DEFAULT_KAFKA = "kafkaListenerContainerFactory";
    private static final Set<String> KAFKA_ERROR_TYPES = Set.of(
            "DefaultErrorHandler", "SeekToCurrentErrorHandler", "CommonErrorHandler", "ErrorHandler");
    private static final Set<String> RETRY_COMPONENTS = Set.of(
            "RetryOperationsInterceptor", "StatefulRetryOperationsInterceptor", "RetryInterceptorBuilder",
            "RepublishMessageRecoverer", "RejectAndDontRequeueRecoverer");

    private final Modules modules;
    private final List<Bean> beans = new ArrayList<>();

    public record Bean(MethodDeclaration method, Set<String> names, String type) {
    }

    public ListenerBeans(ScanContext context, SpringConditions environment) {
        modules = Modules.of(context.sources());
        for (SourceFile source : context.sources()) {
            if (TestPaths.isTest(source.path())) {
                continue;
            }
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                AnnotationExpr bean = Annotations.find(method, "Bean").orElse(null);
                if (bean == null || method.getBody().isEmpty() || TestClasses.isInside(method)
                        || environment.match(method) == SpringConditions.Match.NO
                        || Messaging.ownerOf(method).filter(owner -> environment.match(owner) == SpringConditions.Match.NO).isPresent()) {
                    continue;
                }
                List<String> names = SpringConditions.values(bean, "name", "value");
                beans.add(new Bean(method, names.isEmpty() ? Set.of(method.getNameAsString()) : Set.copyOf(names),
                        LocalTypes.typeName(method.getType())));
            }
        }
    }

    public List<MethodDeclaration> rabbitFactories(MethodDeclaration listener, String name) {
        String requested = name.isBlank() ? DEFAULT_RABBIT : name;
        return beans.stream().filter(bean -> bean.names().contains(requested))
                .map(Bean::method).filter(method -> !modules.areSeparate(listener, method)).toList();
    }

    public boolean interceptsRequeue(MethodDeclaration listener, String name) {
        List<MethodDeclaration> factories = rabbitFactories(listener, name);
        if (factories.size() != 1) {
            return false;
        }
        MethodDeclaration factory = factories.getFirst();
        boolean intercepted = false;
        for (MethodCallExpr call : factory.findAll(MethodCallExpr.class)) {
            if (Evidence.named(call, "setAdviceChain") && !Nodes.isInNestedScope(call, factory)
                    && !ConstantValues.isUnreachable(call, factory) && returnedFactory(factory, call)) {
                intercepted = call.getArguments().stream().anyMatch(RetryBuilderCalls::interceptsRequeue);
            }
        }
        return intercepted;
    }

    public String rabbitMode(MethodDeclaration factory) {
        String mode = "";
        for (MethodCallExpr call : factory.findAll(MethodCallExpr.class)) {
            if (!Evidence.named(call, "setAcknowledgeMode") || call.getArguments().size() != 1
                    || Nodes.isInNestedScope(call, factory) || ConstantValues.isUnreachable(call, factory)
                    || !returnedFactory(factory, call)) {
                continue;
            }
            if (!call.findAncestor(Statement.class).flatMap(Node::getParentNode)
                    .filter(parent -> parent == factory.getBody().orElse(null)).isPresent()) {
                return "";
            }
            Expression value = LocalTypes.initialExpression(call.getArgument(0));
            mode = value.isFieldAccessExpr() && value.asFieldAccessExpr().getScope().toString().endsWith("AcknowledgeMode")
                    ? value.asFieldAccessExpr().getNameAsString() : "";
        }
        return mode;
    }

    public boolean covers(MethodDeclaration listener, String name, boolean rabbit) {
        String fallback = rabbit ? DEFAULT_RABBIT : DEFAULT_KAFKA;
        String requested = name.isBlank() ? fallback : name;
        boolean declared = false;
        boolean standardHandler = false;
        for (Bean bean : beans) {
            if (modules.areSeparate(listener, bean.method())) {
                continue;
            }
            if (!rabbit && KAFKA_ERROR_TYPES.contains(bean.type()) && kafkaHandler(bean.method())) {
                standardHandler = true;
            }
            if (bean.names().contains(requested)) {
                declared = true;
                if (factory(bean.method(), rabbit)) {
                    return true;
                }
            }
        }
        return !declared && standardHandler && fallback.equals(requested);
    }

    public boolean queue(MethodDeclaration listener, String queue) {
        for (Bean bean : beans) {
            if (modules.areSeparate(listener, bean.method()) || !bean.type().equals("Queue")) {
                continue;
            }
            for (ReturnStmt exit : bean.method().findAll(ReturnStmt.class)) {
                Expression value = exit.getExpression().map(LocalTypes::initialExpression).orElse(null);
                if (value == null || ConstantValues.isUnreachable(exit, bean.method())) {
                    continue;
                }
                if (value instanceof ObjectCreationExpr create && !create.getArguments().isEmpty()
                        && text(create.getArgument(0)).equals(queue) && argument(create)) {
                    return true;
                }
                if (value instanceof MethodCallExpr call && builtQueue(call, queue)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean builtQueue(MethodCallExpr builder, String queue) {
        Expression current = builder;
        boolean deadLetter = false;
        for (int step = 0; step < 24 && current instanceof MethodCallExpr call; step++) {
            if (Evidence.named(call, "deadLetterExchange")
                    || Evidence.named(call, "withArgument") && call.getArguments().size() == 2
                    && text(call.getArgument(0)).equals("x-dead-letter-exchange")
                    || Evidence.named(call, "withArguments") && argument(call)) {
                deadLetter = true;
            }
            if (Evidence.named(call, "durable", "nonDurable")) {
                return deadLetter && !call.getArguments().isEmpty() && text(call.getArgument(0)).equals(queue);
            }
            current = call.getScope().map(LocalTypes::initialExpression).orElse(null);
        }
        return false;
    }

    private boolean argument(Node value) {
        return value.findFirst(StringLiteralExpr.class, text -> text.asString().equals("x-dead-letter-exchange")).isPresent();
    }

    private String text(Expression value) {
        return ConstantValues.evaluate(value).map(Object::toString).orElse("");
    }

    private boolean kafkaHandler(MethodDeclaration method) {
        if (!LocalTypes.typeName(method.getType()).equals("ErrorHandler")) {
            return true;
        }
        return method.findFirst(ObjectCreationExpr.class,
                create -> KAFKA_ERROR_TYPES.contains(create.getType().getNameAsString())
                        && !create.getType().getNameAsString().equals("ErrorHandler")).isPresent();
    }

    private boolean factory(MethodDeclaration method, boolean rabbit) {
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (call.getArguments().isEmpty() || Nodes.isInNestedScope(call, method)
                    || ConstantValues.isUnreachable(call, method) || !returnedFactory(method, call)) {
                continue;
            }
            Expression value = Nodes.unwrap(call.getArgument(0));
            if (value.isNullLiteralExpr()) {
                continue;
            }
            if (!rabbit && Evidence.named(call, "setCommonErrorHandler", "setErrorHandler")) {
                return true;
            }
            if (rabbit && Evidence.named(call, "setDefaultRequeueRejected")
                    && ConstantValues.condition(value).filter(flag -> !flag).isPresent()) {
                return true;
            }
            if (rabbit && Evidence.named(call, "setAdviceChain")
                    && call.getArguments().stream().anyMatch(this::retryComponent)) {
                return true;
            }
        }
        return false;
    }

    private boolean returnedFactory(MethodDeclaration method, MethodCallExpr call) {
        Node receiver = call.getScope().flatMap(LocalTypes::aliasRoot).orElse(null);
        return receiver != null && method.findAll(ReturnStmt.class).stream()
                .filter(exit -> Evidence.before(call, exit) && !Nodes.isInNestedScope(exit, method))
                .anyMatch(exit -> exit.getExpression().flatMap(LocalTypes::aliasRoot).orElse(null) == receiver);
    }

    private boolean retryComponent(Expression value) {
        return LocalTypes.typeOf(value).filter(RETRY_COMPONENTS::contains).isPresent()
                || value.findFirst(NameExpr.class, expr -> expr.getNameAsString().equals("RetryInterceptorBuilder")).isPresent();
    }
}

package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.Optional;
import java.util.Set;

/** Точная привязка настроек Spring Retry и AMQP к экземпляру построителя или RetryTemplate. */
public final class RetryBuilderCalls {
    private static final String RETRY = "org.springframework.retry.";
    private static final String TEMPLATE = RETRY + "support.RetryTemplate";
    private static final String AMQP = "org.springframework.amqp.rabbit.config.RetryInterceptorBuilder";
    private static final String INTERCEPTOR = RETRY + "interceptor.RetryInterceptorBuilder";
    private static final String ALWAYS = RETRY + "policy.AlwaysRetryPolicy";
    private static final Set<String> CHAIN = Set.of("retryPolicy", "maxAttempts", "retryOperations", "backOffOptions",
            "backOffPolicy", "recoverer", "keyGenerator", "newMessageIdentifier", "customPolicy", "infiniteRetry",
            "noBackoff", "fixedBackoff", "exponentialBackoff", "retryOn", "notRetryOn", "withListener",
            "traversingCauses", "label");

    public enum Style {
        TEMPLATE, BUILDER, AMQP, INTERCEPTOR
    }

    public record Receiver(Node root, Style style) {
    }

    private RetryBuilderCalls() {
    }

    public static boolean interceptsRequeue(Expression expression) {
        Expression current = LocalTypes.initialExpression(expression);
        boolean unlimited = false;
        boolean terminal = false;
        for (int step = 0; step < 32 && current instanceof MethodCallExpr call; step++) {
            if (call.getScope().isEmpty()) {
                return false;
            }
            if (Evidence.named(call, "stateless", "stateful")) {
                return factory(call.getScope().get(), AMQP) && (unlimited || terminal);
            }
            if (Evidence.named(call, "retryPolicy")) {
                unlimited = unbounded(call);
            }
            if (Evidence.named(call, "recoverer") && call.getArguments().size() == 1) {
                Expression handler = LocalTypes.initialExpression(call.getArgument(0));
                if (handler instanceof ObjectCreationExpr create) {
                    String name = create.getType().getNameAsString();
                    terminal = (name.equals("RejectAndDontRequeueRecoverer") || name.equals("RepublishMessageRecoverer"))
                            && LibraryTypes.isType(create.getType(), "org.springframework.amqp.rabbit.retry." + name);
                }
            }
            current = LocalTypes.initialExpression(call.getScope().get());
        }
        return false;
    }

    public static boolean unbounded(MethodCallExpr call) {
        if (Evidence.named(call, "infiniteRetry")) {
            return call.getArguments().isEmpty();
        }
        if (!Evidence.named(call, "setRetryPolicy", "retryPolicy", "customPolicy") || call.getArguments().size() != 1) {
            return false;
        }
        Expression policy = LocalTypes.initialExpression(call.getArgument(0));
        return policy instanceof ObjectCreationExpr create && create.getAnonymousClassBody().isEmpty()
                && LibraryTypes.isType(create.getType(), ALWAYS);
    }

    public static Optional<Receiver> receiver(MethodCallExpr setting) {
        if (setting.getScope().isEmpty()) {
            return Optional.empty();
        }
        Expression current = setting.getScope().get();
        for (int step = 0; step < 32; step++) {
            current = LocalTypes.initialExpression(current);
            if (current instanceof MethodCallExpr call && call.getScope().isPresent()) {
                Expression owner = call.getScope().get();
                if (Evidence.named(call, "stateless", "stateful")) {
                    if (factory(owner, AMQP)) {
                        return Optional.of(new Receiver(call, Style.AMQP));
                    }
                    if (factory(owner, INTERCEPTOR)) {
                        return Optional.of(new Receiver(call, Style.INTERCEPTOR));
                    }
                }
                if (Evidence.named(call, "builder") && factory(owner, TEMPLATE)) {
                    return Optional.of(new Receiver(call, Style.BUILDER));
                }
                if (CHAIN.contains(call.getNameAsString())) {
                    current = owner;
                    continue;
                }
            }
            if (current instanceof ObjectCreationExpr create && create.getAnonymousClassBody().isEmpty()) {
                if (LibraryTypes.isType(create.getType(), TEMPLATE)) {
                    return Optional.of(new Receiver(create, Style.TEMPLATE));
                }
                if (LibraryTypes.isType(create.getType(), TEMPLATE + "Builder")) {
                    return Optional.of(new Receiver(create, Style.BUILDER));
                }
            }
            Node declaration = LocalTypes.aliasRoot(current).orElse(null);
            if (declaration != null && !ConstantValues.isReassigned(declaration) && LibraryTypes.isType(current, TEMPLATE)) {
                return Optional.of(new Receiver(declaration, Style.TEMPLATE));
            }
            return Optional.empty();
        }
        return Optional.empty();
    }

    private static boolean factory(Expression owner, String qualified) {
        String name = qualified.substring(qualified.lastIndexOf('.') + 1);
        return owner.isNameExpr() && owner.asNameExpr().getNameAsString().equals(name)
                && LibraryTypes.imported(owner, qualified, name)
                || owner.isFieldAccessExpr() && owner.toString().equals(qualified);
    }
}

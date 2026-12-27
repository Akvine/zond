package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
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

public final class AtomicEffects {
    private static final String JDK = "java.util.concurrent.atomic.";
    private static final Set<String> ATOMICS = Set.of("AtomicInteger", "AtomicLong", "AtomicReference",
            "AtomicIntegerArray", "AtomicLongArray", "AtomicReferenceArray", "AtomicIntegerFieldUpdater",
            "AtomicLongFieldUpdater", "AtomicReferenceFieldUpdater");
    private static final Set<String> MUTATORS = Set.of("set", "lazySet", "incrementAndGet", "getAndIncrement",
            "decrementAndGet", "getAndDecrement", "addAndGet", "getAndAdd", "getAndSet", "increment", "decrement",
            "accumulateAndGet", "getAndAccumulate", "compareAndSet", "updateAndGet", "getAndUpdate");
    private static final Set<String> COLLECTIONS = Set.of("List", "Set", "Map", "ArrayList", "LinkedList", "HashSet",
            "HashMap", "ConcurrentHashMap", "Queue", "Collection", "ConcurrentLinkedQueue", "CopyOnWriteArrayList");

    private AtomicEffects() {
    }

    public static void inspect(Review scan) {
        scan.calls("updateAndGet", "getAndUpdate", "accumulateAndGet", "getAndAccumulate")
                .filter(call -> !call.getArguments().isEmpty() && atomic(call) && !TestClasses.isInside(call))
                .filter(call -> Evidence.method(call).filter(owner -> ConstantValues.isUnreachable(call, owner)).isEmpty())
                .forEach(call -> check(scan, call));
    }

    private static void check(Review scan, MethodCallExpr call) {
        Expression function = LocalTypes.initialExpression(call.getArguments().getLast().orElseThrow());
        if (function instanceof LambdaExpr lambda) {
            if (hasEffect(lambda.getBody())) {
                report(scan, call);
            }
        } else if (function instanceof MethodReferenceExpr reference && reference.getScope().isThisExpr()) {
            List<MethodDeclaration> owners = call.findAncestor(ClassOrInterfaceDeclaration.class)
                    .map(type -> type.getMethodsByName(reference.getIdentifier())).orElse(List.of());
            if (owners.size() == 1 && owners.getFirst().getBody().filter(AtomicEffects::hasEffect).isPresent()) {
                report(scan, call);
            }
        }
    }

    private static void report(Review scan, MethodCallExpr call) {
        scan.report(call, "При конкуренции " + call.getNameAsString() + " может повторить функцию обновления. "
                + "Выполняйте запись или отправку один раз после успешного обновления");
    }

    private static boolean atomic(MethodCallExpr call) {
        String type = Evidence.receiverType(call);
        return ATOMICS.contains(type) && call.getScope()
                .filter(scope -> LibraryTypes.compatible(scope, type, JDK + type)).isPresent();
    }

    private static boolean hasEffect(Node body) {
        return body.findAll(MethodCallExpr.class).stream().anyMatch(call -> active(call, body)
                && (externalMutation(call, body) || Evidence.writes(call) || Messaging.describeSend(call).isPresent()))
                || body.findAll(AssignExpr.class).stream()
                .anyMatch(write -> active(write, body) && field(write.getTarget()))
                || body.findAll(UnaryExpr.class).stream().anyMatch(update -> active(update, body)
                && changing(update) && field(update.getExpression()));
    }

    private static boolean active(Node action, Node body) {
        return !Nodes.isInNestedScope(action, body) && !ConstantValues.isUnreachable(action, body);
    }

    private static boolean externalMutation(MethodCallExpr call, Node body) {
        if (call.getScope().isEmpty()) {
            return false;
        }
        Expression scope = call.getScope().orElseThrow();
        Node owner = LocalTypes.aliasRoot(scope).orElse(null);
        if (owner == null || Nodes.isInside(owner, body)) {
            return false;
        }
        if (MUTATORS.contains(call.getNameAsString()) && atomic(call)) {
            return true;
        }
        String type = Evidence.receiverType(call);
        String namespace = type.startsWith("Concurrent") || type.startsWith("CopyOnWrite")
                ? "java.util.concurrent." : "java.util.";
        return COLLECTIONS.contains(type) && Evidence.named(call, "put", "add", "addAll", "offer", "remove", "clear")
                && LibraryTypes.compatible(scope, type, namespace + type);
    }

    private static boolean field(Expression value) {
        return LocalTypes.findDeclaration(value).flatMap(Node::getParentNode).filter(FieldDeclaration.class::isInstance)
                .isPresent();
    }

    private static boolean changing(UnaryExpr update) {
        return switch (update.getOperator()) {
            case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT -> true;
            default -> false;
        };
    }
}

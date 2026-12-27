package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.logical.NonNullChecks;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.StageSuccess;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class OutboxConfirmations {
    private static final String[] MARKS = {"markSent", "markAsSent", "markPublished", "markAsPublished",
            "setSent", "setPublished", "setStatus", "setState", "delete", "deleteById"};
    private static final Set<String> SUCCESS = Set.of("SENT", "PUBLISHED", "DELIVERED");

    private OutboxConfirmations() {
    }

    public static void inspect(Review scan) {
        scan.calls(MARKS).filter(OutboxConfirmations::marksDelivery).filter(mark -> !TestClasses.isInside(mark))
                .forEach(mark -> Evidence.method(mark).filter(method -> !ConstantValues.isUnreachable(mark, method))
                        .ifPresent(method -> inspect(scan, method, mark)));
    }

    private static boolean marksDelivery(MethodCallExpr mark) {
        if (!(Evidence.receiver(mark) + Evidence.receiverType(mark)).toLowerCase(Locale.ROOT).contains("outbox")) {
            return false;
        }
        if (Evidence.named(mark, "setSent", "setPublished")) {
            return mark.getArguments().size() == 1
                    && ConstantValues.condition(mark.getArgument(0)).orElse(false);
        }
        if (Evidence.named(mark, "setStatus", "setState")) {
            if (mark.getArguments().size() != 1) {
                return false;
            }
            String status = Evidence.literal(mark.getArgument(0));
            return SUCCESS.contains(status.substring(status.lastIndexOf('.') + 1));
        }
        return true;
    }

    private static void inspect(Review scan, MethodDeclaration method, MethodCallExpr mark) {
        List<MethodCallExpr> sends = Evidence.inside(method).filter(KafkaPublishing::sends)
                .filter(send -> !ConstantValues.isUnreachable(send, method) && !Branches.areExclusive(send, mark))
                .toList();
        if (sends.isEmpty()) {
            return;
        }
        LambdaExpr callback = mark.findAncestor(LambdaExpr.class).orElse(null);
        for (MethodCallExpr send : sends) {
            if (differentEvent(send, mark)) {
                continue;
            }
            if (callback != null && callback.getParentNode().orElse(null) instanceof MethodCallExpr operation
                    && (operation == send || operation.getScope().filter(scope -> StageSuccess.related(scope, send)).isPresent())) {
                if (mayRunOnFailure(callback, operation, send, mark)) {
                    scan.report(mark, "Этот обработчик меняет статус outbox и при ошибке доставки. Проверьте результат Kafka");
                }
                return;
            }
            MethodCallExpr transaction = KafkaPublishing.transaction(send);
            if (transaction != null && Evidence.before(transaction, mark)
                    || !Evidence.before(send, mark) || CodeContexts.isDeferred(mark)
                    || callback != send.findAncestor(LambdaExpr.class).orElse(null)) {
                continue;
            }
            if (!StageSuccess.awaited(send, mark)) {
                scan.report(mark, "Сначала дождитесь успешного результата " + Evidence.receiver(send) + ".send");
                return;
            }
        }
    }

    private static boolean mayRunOnFailure(LambdaExpr callback, MethodCallExpr operation,
            MethodCallExpr send, MethodCallExpr mark) {
        if (operation == send && !KafkaPublishing.callback(send)) {
            return false;
        }
        if (Evidence.named(operation, "addCallback")) {
            return operation.getArguments().size() == 2 && operation.getArgument(1) == callback;
        }
        String name = operation.getNameAsString();
        if (name.startsWith("exceptionally")) {
            return true;
        }
        if (operation != send && !Evidence.named(operation, "whenComplete", "whenCompleteAsync", "handle", "handleAsync")) {
            return name.startsWith("then") && operation.getScope().isPresent()
                    && !StageSuccess.requiresSuccess(operation.getScope().orElseThrow(), send);
        }
        if (callback.getParameters().size() != 2) {
            return false;
        }
        String result = callback.getParameter(0).getNameAsString();
        String error = callback.getParameter(1).getNameAsString();
        return !Guards.guardedByBranch(mark, (test, truth) ->
                NonNullChecks.provesNonNull(test, !truth, error) || NonNullChecks.provesNonNull(test, truth, result));
    }

    private static boolean differentEvent(MethodCallExpr send, MethodCallExpr mark) {
        if (send.getArguments().isEmpty()) {
            return false;
        }
        Expression payload = send.getArguments().getLast().orElseThrow();
        Node event = propertyOwner(payload);
        Node recorded = Evidence.named(mark, "setStatus", "setState", "setPublished", "setSent")
                ? mark.getScope().flatMap(LocalTypes::aliasRoot).orElse(null)
                : mark.getArguments().getFirst().map(OutboxConfirmations::propertyOwner).orElse(null);
        return event != null && recorded != null && event != recorded
                && send.getArguments().stream().noneMatch(value -> propertyOwner(value) == recorded);
    }

    private static Node propertyOwner(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value instanceof MethodCallExpr getter && getter.getArguments().isEmpty()) {
            return getter.getScope().flatMap(LocalTypes::aliasRoot).orElse(null);
        }
        if (value.isFieldAccessExpr()) {
            return LocalTypes.aliasRoot(value.asFieldAccessExpr().getScope()).orElse(null);
        }
        return null;
    }
}

package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static ru.akvine.zond.rules.support.Evidence.*;

/** У подтверждения и записи сохраняется место вызова в слушателе для сопоставления веток. */
public final class DeliverySteps {
    public enum Action {
        ACCEPT, REQUEUE, WRITE
    }

    public record Step(MethodCallExpr site, MethodCallExpr operation, Action action) {
    }

    private final Review scan;
    private final boolean kafka;
    private final boolean rabbit;
    private final List<Step> steps = new ArrayList<>();
    private int remaining = 128;

    public DeliverySteps(Review scan, MethodDeclaration listener) {
        this.scan = scan;
        this.kafka = listens(listener, "KafkaListener", "KafkaHandler");
        this.rabbit = listens(listener, "RabbitListener", "RabbitHandler");
    }

    public static boolean listens(MethodDeclaration method, String listener, String handler) {
        return Annotations.has(method, listener)
                || Annotations.has(method, handler) && method.findAncestor(TypeDeclaration.class)
                        .filter(type -> Annotations.has(type, listener)).isPresent();
    }

    public List<Step> collect(List<MethodCallExpr> calls) {
        for (MethodCallExpr call : calls) {
            follow(call, call, null, 0);
        }
        return steps;
    }

    public void follow(MethodCallExpr site, MethodCallExpr call, Parameter forwarded, int depth) {
        if (CodeContexts.isDeferred(call)) {
            return;
        }
        MethodDeclaration next = target(scan, call).orElse(null);
        if (next != null && TransactionScopes.throughProxy(call, next) && TransactionScopes.isAsync(next)) {
            return;
        }
        if (writes(call) || named(call, "charge", "debit", "send", "convertAndSend")) {
            steps.add(new Step(site, call, Action.WRITE));
            return;
        }
        if (named(call, "acknowledge", "basicAck", "nack", "basicNack", "basicReject")) {
            if (depth > 0 && (forwarded == null
                    || call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) != forwarded)) {
                return;
            }
            boolean kafkaAck = kafka && receiverType(call).equals("Acknowledgment");
            boolean channel = rabbit && receiverType(call).equals("Channel");
            if (kafkaAck && named(call, "acknowledge") || channel && named(call, "basicAck")) {
                steps.add(new Step(site, call, Action.ACCEPT));
            } else if (kafkaAck && named(call, "nack") || channel && named(call, "basicNack", "basicReject")
                    && !call.getArguments().isEmpty() && call.getArgument(call.getArguments().size() - 1).isBooleanLiteralExpr()
                    && call.getArgument(call.getArguments().size() - 1).asBooleanLiteralExpr().getValue()) {
                steps.add(new Step(site, call, Action.REQUEUE));
            }
            return;
        }
        if (depth >= 4 || remaining <= 0) {
            return;
        }
        if (next == null) {
            return;
        }
        if (Annotations.has(next, "Modifying")) {
            steps.add(new Step(site, call, Action.WRITE));
            return;
        }
        if (next.getBody().isEmpty() || next.getParameters().size() != call.getArguments().size()) {
            return;
        }
        remaining--;
        Parameter parameter = null;
        for (int i = 0; i < next.getParameters().size(); i++) {
            Expression argument = Nodes.unwrap(call.getArgument(i));
            if (LocalTypes.findDeclaration(argument).orElse(null) instanceof Parameter source
                    && (depth == 0 || source == forwarded)
                    && Set.of("Acknowledgment", "Channel").contains(LocalTypes.typeName(source.getType()))) {
                parameter = next.getParameter(i);
            }
        }
        for (MethodCallExpr nested : inside(next).toList()) {
            follow(site, nested, parameter, depth + 1);
        }
    }

    public static boolean precedes(Step first, Step second) {
        if (first.site() != second.site()) {
            return before(first.site(), second.site()) && !exitsAfter(first, second);
        }
        return method(first.operation()).orElse(null) == method(second.operation()).orElse(null)
                && before(first.operation(), second.operation());
    }

    /** Подтверждение в helper может означать, что слушатель сразу завершает обработку. */
    public static boolean exitsAfter(Step first, Step second) {
        if (first.site() == first.operation()) {
            return false;
        }
        IfStmt branch = first.site().findAncestor(IfStmt.class).orElse(null);
        if (branch == null || branch.isAncestorOf(second.site())
                || !before(branch, second.site())) {
            return false;
        }
        Expression test = Nodes.unwrap(branch.getCondition());
        boolean negated = test instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT;
        if ((negated ? Nodes.unwrap(test.asUnaryExpr().getExpression()) : test) != first.site()) {
            return false;
        }
        Statement action = first.operation().findAncestor(Statement.class).orElse(null);
        if (action == null || !(action.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        for (int i = 1; i < block.getStatements().size(); i++) {
            if (block.getStatement(i - 1) == action && block.getStatement(i) instanceof ReturnStmt result
                    && result.getExpression().orElse(null) instanceof BooleanLiteralExpr flag) {
                return flag.getValue() != negated ? QueryVariants.terminates(branch.getThenStmt())
                        : branch.getElseStmt().filter(QueryVariants::terminates).isPresent();
            }
        }
        return false;
    }

    public static boolean guarded(MethodDeclaration listener, List<MethodCallExpr> calls, Step write) {
        if (Annotations.has(listener, "Idempotent")) {
            return true;
        }
        for (MethodCallExpr call : calls) {
            if (!named(call, "putIfAbsent", "saveIfAbsent", "existsById", "setIfAbsent")
                    || !before(call, write.site()) || CodeContexts.isDeferred(call)) {
                continue;
            }
            IfStmt branch = call.findAncestor(IfStmt.class).orElse(null);
            if (branch == null || !branch.getCondition().isAncestorOf(call) && branch.getCondition() != call) {
                continue;
            }
            if (branch.isAncestorOf(write.site()) || QueryVariants.terminates(branch.getThenStmt())
                    && branch.getParentNode().orElse(null) instanceof BlockStmt block && block.isAncestorOf(write.site())) {
                return true;
            }
        }
        return false;
    }
}

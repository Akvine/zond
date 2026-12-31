package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.JdbcBatchRows;
import ru.akvine.zond.rules.support.JdbcBatches;
import ru.akvine.zond.rules.support.JdbcReceivers;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Получатель и границы пакета восстанавливаются для каждого Statement независимо от соседних команд. */
public final class WriteBatches {
    private static final Set<String> EVENTS = Set.of("addBatch", "clearBatch", "executeBatch", "executeLargeBatch");
    private final Map<Node, Map<Node, List<MethodCallExpr>>> byStatement = new IdentityHashMap<>();

    public static boolean explicitOne(MethodCallExpr batch) {
        return batch.getArguments().size() == 4 && JdbcBatches.isBatchUpdate(batch)
                && IterationBounds.nonNegative(batch.getArgument(2)) == 1
                && !IterationBounds.atMostOne(batch.getArgument(1));
    }

    public static boolean singleRow(MethodCallExpr batch) {
        if (!JdbcBatches.isBatchUpdate(batch) || batch.getArguments().isEmpty()) {
            return false;
        }
        if (batch.getArguments().size() == 1) {
            Expression sql = LocalTypes.initialExpression(batch.getArgument(0));
            if (sql.isStringLiteralExpr() || sql.isTextBlockLiteralExpr()
                    || sql.isBinaryExpr() && sql.asBinaryExpr().getOperator()
                    == BinaryExpr.Operator.PLUS) {
                return true;
            }
        }
        if (batch.getArguments().size() > 1 && batch.getArgument(1).isStringLiteralExpr()) {
            return false;
        }
        return JdbcBatchRows.atMostOne(batch) && !JdbcBatchRows.empty(batch);
    }

    public boolean singleton(MethodCallExpr execute) {
        if (execute.getNameAsString().equals("batchUpdate")) {
            return singleRow(execute);
        }
        Node scope = Nodes.enclosingCallable(execute).orElse(null);
        if (scope == null || !JdbcBatches.isExecuteBatch(execute)) {
            return false;
        }
        List<MethodCallExpr> events = byStatement.computeIfAbsent(scope, WriteBatches::index).get(execute);
        if (events == null) {
            return false;
        }
        Node loop = Loops.enclosingIteration(execute).orElse(null);
        MethodCallExpr added = null;
        boolean multiple = false;
        for (MethodCallExpr event : events) {
            if (event == execute) {
                break;
            }
            if (Branches.areExclusive(event, execute) || ConstantValues.isUnreachable(event, null)) {
                continue;
            }
            if (!event.getNameAsString().equals("addBatch")) {
                if (!Branches.isConditionalBefore(event, execute)) {
                    added = null;
                    multiple = false;
                }
                continue;
            }
            if (loop != null && !Nodes.isInside(event, loop)) {
                continue;
            }
            multiple |= added != null || Loops.enclosingIteration(event).orElse(null) != loop;
            added = event;
        }
        return !multiple && added != null && !BatchIntervals.grouped(execute, added, loop);
    }

    public static Map<Node, List<MethodCallExpr>> index(Node owner) {
        JdbcReceivers.Scope receivers = new JdbcReceivers.Scope(owner);
        Map<Node, List<MethodCallExpr>> groups = new IdentityHashMap<>();
        Map<Node, List<MethodCallExpr>> executions = new IdentityHashMap<>();
        for (MethodCallExpr event : owner.findAll(MethodCallExpr.class)) {
            if (!EVENTS.contains(event.getNameAsString()) || event.getScope().isEmpty()
                    || Nodes.enclosingCallable(event).orElse(null) != owner) {
                continue;
            }
            Node statement = receivers.receiver(event);
            if (statement == null) {
                continue;
            }
            List<MethodCallExpr> group = groups.computeIfAbsent(statement, ignored -> new ArrayList<>());
            group.add(event);
            if (Evidence.named(event, "executeBatch", "executeLargeBatch")) {
                executions.put(event, group);
            }
        }
        return executions;
    }
}

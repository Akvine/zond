package ru.akvine.zond.rules.support.jdbc;

import com.github.javaparser.Position;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.JdbcReceivers;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ResultSetReaders;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Вычисляет происхождение и состояние курсоров один раз независимо от выбранных проверок. */
public final class JdbcCursors {
    private static final Set<String> INVALIDATE = Set.of("close", "execute", "executeUpdate", "executeLargeUpdate",
            "executeQuery", "executeBatch", "executeLargeBatch", "getMoreResults");

    public enum Kind {
        POSITION, CLOSED_BY_OWNER, NULL_INDICATOR
    }

    public record Finding(Kind kind, MethodCallExpr cursor, Node cause, MethodCallExpr operation, String message) {
        public void report(Review scan) {
            if (scan.explainPaths() && cause != cursor) {
                scan.report(operation.getName(), message, List.of(
                        scan.step(cursor, "Получен ResultSet", 0), scan.step(cause, "Состояние курсора изменилось", 0),
                        scan.step(operation, "Использование курсора", 0)));
            } else if (scan.explainPaths()) {
                scan.report(operation.getName(), message, List.of(
                        scan.step(cursor, "Получен ResultSet", 0), scan.step(operation, "Использование курсора", 0)));
            } else {
                scan.report(operation.getName(), message);
            }
        }
    }

    public record Index(List<Finding> findings) {
    }

    private final Node owner;
    private final JdbcReceivers.Scope handles;
    private final List<MethodCallExpr> calls;
    private final Map<MethodCallExpr, Node> receivers = new IdentityHashMap<>();

    private JdbcCursors(Node owner) {
        this.owner = owner;
        handles = new JdbcReceivers.Scope(owner);
        calls = owner.findAll(MethodCallExpr.class).stream()
                .filter(call -> !Nodes.isInNestedScope(call, owner))
                .sorted(Comparator.comparing(call -> call.getEnd().orElse(Position.HOME))).toList();
    }

    public static void inspect(Review scan, Kind kind) {
        Index index = scan.context().indexes().module(Index.class, () -> build(scan));
        for (Finding finding : index.findings()) {
            if (finding.kind() == kind) {
                finding.report(scan);
            }
        }
    }

    private static Index build(Review scan) {
        List<Finding> findings = new ArrayList<>();
        Set<Node> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        scan.calls("executeQuery", "getGeneratedKeys", "getResultSet")
                .filter(call -> call.getScope().isPresent())
                .forEach(call -> {
                    Node owner = Nodes.enclosingCallable(call).orElse(null);
                    if (owner == null) {
                        return;
                    }
                    Node body = call.findAncestor(LambdaExpr.class)
                            .filter(lambda -> Nodes.isInside(lambda, owner)).map(Node.class::cast).orElse(owner);
                    if (visited.add(body)) {
                        new JdbcCursors(body).analyze(findings);
                    }
                });
        return new Index(List.copyOf(findings));
    }

    private void analyze(List<Finding> findings) {
        Map<MethodCallExpr, List<MethodCallExpr>> uses = new IdentityHashMap<>();
        for (MethodCallExpr event : calls) {
            if (JdbcHandles.cursor(event, handles)) {
                uses.put(event, new ArrayList<>());
            }
            if (uses.isEmpty() || event.getScope().isEmpty()) {
                continue;
            }
            Node receiver = handles.receiver(event);
            receivers.put(event, receiver);
            List<MethodCallExpr> events = uses.get(JdbcReceivers.valueOf(receiver));
            if (events != null && !ConstantValues.isUnreachable(event, owner)) {
                events.add(event);
            }
        }
        for (MethodCallExpr cursor : calls) {
            List<MethodCallExpr> events = uses.get(cursor);
            if (events != null && !events.isEmpty()) {
                inspect(cursor, events, findings);
            }
        }
    }

    private void inspect(MethodCallExpr cursor, List<MethodCallExpr> events, List<Finding> findings) {
        Node statement = receivers.get(cursor);
        Expression source = JdbcReceivers.valueOf(statement);
        Node connection = source instanceof MethodCallExpr factory && JdbcHandles.factory(factory)
                ? handles.receiver(factory) : null;
        List<MethodCallExpr> prior = new ArrayList<>();
        for (MethodCallExpr event : events) {
            String name = event.getNameAsString();
            boolean read = ResultSetReaders.getter(event) && !name.equals("findColumn");
            boolean indicator = name.equals("wasNull") && event.getArguments().isEmpty();
            if (read || indicator || CursorPosition.moves(event)) {
                if (prior.stream().anyMatch(call -> call.getNameAsString().equals("close") && Evidence.before(call, event))) {
                    // Прямое закрытие относится к общему анализу ресурсов (jr:440).
                    continue;
                }
                Node invalid = invalidation(cursor, event, statement, connection);
                if (invalid != null) {
                    findings.add(new Finding(Kind.CLOSED_BY_OWNER, cursor, invalid, event,
                            "Повторное выполнение Statement, переход к следующему результату или закрытие владельца "
                                    + "может закрыть предыдущий ResultSet. Завершите чтение до этой операции."));
                } else if (read || indicator) {
                    boolean escaped = escaped(cursor, event);
                    if (read) {
                        CursorPosition.check(cursor, event, prior, escaped, findings);
                    } else {
                        CursorNull.check(cursor, event, prior, escaped, findings);
                    }
                }
            }
            prior.add(event);
        }
    }

    private Node invalidation(MethodCallExpr cursor, MethodCallExpr event, Node statement, Node connection) {
        if (statement == null) {
            return null;
        }
        for (MethodCallExpr other : calls) {
            String name = other.getNameAsString();
            if (!INVALIDATE.contains(name) || !Evidence.between(cursor, other, event)
                    || Branches.isConditionalBefore(other, event) || ConstantValues.isUnreachable(other, owner)) {
                continue;
            }
            Node receiver = receivers.get(other);
            if (name.equals("close") && connection != null && receiver == connection) {
                return other;
            }
            if (receiver == statement && (!name.equals("getMoreResults") || CursorPosition.closesCurrent(other))) {
                return other;
            }
        }
        for (TryStmt block : owner.findAll(TryStmt.class)) {
            if (!Nodes.isInside(cursor, block) || !Evidence.before(block.getTryBlock(), event)) {
                continue;
            }
            for (Expression resource : block.getResources()) {
                if (resource.isVariableDeclarationExpr()) {
                    if (resource.asVariableDeclarationExpr().getVariables().stream()
                            .anyMatch(item -> item == statement || item == connection)) {
                        return resource;
                    }
                } else {
                    Node released = handles.origin(resource);
                    if (released == statement || released != null && released == connection) {
                        return resource;
                    }
                }
            }
        }
        return null;
    }

    private boolean escaped(MethodCallExpr cursor, MethodCallExpr event) {
        for (MethodCallExpr call : calls) {
            if (!call.getArguments().isEmpty() && Evidence.between(cursor, call, event)
                    && call.getArguments().stream().map(handles::origin).map(JdbcReceivers::valueOf)
                    .anyMatch(value -> value == cursor)) {
                return true;
            }
        }
        return false;
    }
}

package ru.akvine.zond.rules.support.jdbc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.JdbcReceivers;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.List;
import java.util.Set;

/** Предусловия JDBC Statement. Параметры JdbcTemplate и его значения по умолчанию сюда не относятся. */
public final class JdbcStatements {
    private static final Set<String> EXECUTE_SQL = Set.of(
            "execute", "executeQuery", "executeUpdate", "executeLargeUpdate", "addBatch");
    private static final Set<String> LIMITS = Set.of(
            "setMaxRows", "setLargeMaxRows", "setMaxFieldSize", "setQueryTimeout", "setFetchSize");

    private JdbcStatements() {
    }

    public static void prepared(Review scan) {
        scan.calls(EXECUTE_SQL.toArray(String[]::new))
                .filter(call -> !call.getArguments().isEmpty() && call.getScope().isPresent())
                .forEach(call -> {
                    Node owner = Nodes.enclosingCallable(call).orElse(null);
                    if (owner == null || JdbcHandles.kind(call, new JdbcReceivers.Scope(owner)) != JdbcHandles.Kind.PREPARED
                            || PreparedDelegation.forwards(call, owner) || ConstantValues.isUnreachable(call, owner)) {
                        return;
                    }
                    scan.report(call.getName(), "SQL уже передан при создании PreparedStatement или CallableStatement. "
                            + "Драйвер может отклонить вызов " + call.getNameAsString()
                            + " с текстом SQL. Используйте перегрузку без аргументов.");
                });
    }

    public static void limits(Review scan) {
        scan.calls(LIMITS.toArray(String[]::new)).filter(call -> call.getArguments().size() == 1).forEach(call -> {
            Long limit = ConstantValues.evaluate(call.getArgument(0)).filter(Number.class::isInstance)
                    .map(Number.class::cast).map(Number::longValue).orElse(null);
            if (limit == null || limit >= 0) {
                return;
            }
            // Специальный режим потокового чтения MySQL Connector/J.
            if (call.getNameAsString().equals("setFetchSize") && limit == Integer.MIN_VALUE) {
                return;
            }
            Node owner = Nodes.enclosingCallable(call).orElse(null);
            if (owner != null && JdbcHandles.kind(call, new JdbcReceivers.Scope(owner)) != JdbcHandles.Kind.OTHER
                    && !ConstantValues.isUnreachable(call, owner)) {
                scan.report(call.getArgument(0), "JDBC Statement." + call.getNameAsString()
                        + " ожидает неотрицательное значение, получено " + limit
                        + ". Проверьте контракт конкретного драйвера.");
            }
        });
    }

    public static void autoCommit(Review scan) {
        scan.calls("commit", "rollback", "setSavepoint", "releaseSavepoint")
                .filter(operation -> operation.getScope().filter(JdbcHandles::connection).isPresent())
                .forEach(operation -> boundary(scan, operation));
    }

    private static void boundary(Review scan, MethodCallExpr operation) {
        Node owner = Nodes.enclosingCallable(operation).orElse(null);
        if (owner == null || ConstantValues.isUnreachable(operation, owner)) {
            return;
        }
        Node scope = operation.findAncestor(LambdaExpr.class)
                .filter(lambda -> Nodes.isInside(lambda, owner)).map(Node.class::cast).orElse(owner);
        JdbcReceivers.Scope handles = new JdbcReceivers.Scope(owner);
        Node connection = handles.receiver(operation);
        if (connection == null) {
            return;
        }
        MethodCallExpr last = null;
        for (MethodCallExpr call : scope.findAll(MethodCallExpr.class)) {
            if (!Evidence.before(call, operation) || Nodes.isInNestedScope(call, scope)
                    || ConstantValues.isUnreachable(call, scope)) {
                continue;
            }
            if (call.getArguments().stream().anyMatch(arg -> handles.origin(arg) == connection)) {
                last = null;
            }
            if (call.getNameAsString().equals("setAutoCommit") && call.getArguments().size() == 1
                    && handles.receiver(call) == connection) {
                last = call;
            }
        }
        if (last == null || Branches.isConditionalBefore(last, operation)
                || !ConstantValues.condition(last.getArgument(0)).orElse(false)) {
            return;
        }
        String advice = "При autoCommit=true драйвер может отклонить " + operation.getNameAsString()
                + "(). Проверьте режим этого соединения и границы ручной транзакции.";
        if (scan.explainPaths()) {
            scan.report(operation.getName(), advice, List.of(scan.step(last, "Включён autoCommit", 0),
                    scan.step(operation, "Ручное управление транзакцией", 0)));
        } else {
            scan.report(operation.getName(), advice);
        }
    }
}

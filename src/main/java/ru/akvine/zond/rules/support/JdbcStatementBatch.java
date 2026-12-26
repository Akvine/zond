package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;

import java.util.Optional;
import java.util.Set;

/** Связывает executeBatch с конкретным Statement и режимом создавшего его Connection. */
public final class JdbcStatementBatch {
    private static final Set<String> FACTORIES = Set.of("prepareStatement", "createStatement", "prepareCall");
    private static final Set<String> RESETS = Set.of("clearBatch", "executeBatch", "executeLargeBatch");

    public enum AutoCommit {
        DEFAULT, ENABLED, DISABLED, UNCERTAIN, EXTERNAL
    }

    private final Node owner;
    private final Node statement;
    private final Node connection;
    private final MethodCallExpr execution;

    private JdbcStatementBatch(Node owner, Node statement, Node connection, MethodCallExpr execution) {
        this.owner = owner;
        this.statement = statement;
        this.connection = connection;
        this.execution = execution;
    }

    public static Optional<JdbcStatementBatch> of(MethodCallExpr execution) {
        Node owner = Nodes.enclosingCallable(execution).orElse(null);
        if (owner == null || !JdbcBatches.isExecuteBatch(execution)) {
            return Optional.empty();
        }
        Node statement = JdbcReceivers.receiver(execution, owner);
        if (!(JdbcReceivers.valueOf(statement) instanceof MethodCallExpr factory)
                || !FACTORIES.contains(factory.getNameAsString())) {
            return Optional.empty();
        }
        Node connection = JdbcReceivers.receiver(factory, owner);
        if (connection == null) {
            return Optional.empty();
        }
        return Optional.of(new JdbcStatementBatch(owner, statement, connection, execution));
    }

    public Optional<Expression> sql() {
        if (JdbcReceivers.valueOf(statement) instanceof MethodCallExpr call
                && !call.getNameAsString().equals("createStatement") && !call.getArguments().isEmpty()) {
            return Optional.of(call.getArgument(0));
        }
        return Optional.empty();
    }

    public AutoCommit autoCommit() {
        AutoCommit state = JdbcReceivers.valueOf(connection) instanceof MethodCallExpr source
                && source.getNameAsString().equals("getConnection") ? AutoCommit.DEFAULT : AutoCommit.EXTERNAL;
        for (MethodCallExpr call : owner.findAll(MethodCallExpr.class)) {
            if (!"setAutoCommit".equals(call.getNameAsString()) || call.getArguments().size() != 1
                    || !Evidence.before(call, execution) || Nodes.isInNestedScope(call, owner)
                    || JdbcReceivers.receiver(call, owner) != connection) {
                continue;
            }
            Optional<Boolean> enabled = ConstantValues.condition(call.getArgument(0));
            if (enabled.isEmpty() || Branches.isConditionalBefore(call, execution)) {
                state = AutoCommit.UNCERTAIN;
            } else {
                state = enabled.get() ? AutoCommit.ENABLED : AutoCommit.DISABLED;
            }
        }
        // commit и rollback заканчивают текущую транзакцию, но не переключают autoCommit.
        return state;
    }

    public boolean atMostOne() {
        int added = 0;
        for (NameExpr use : owner.findAll(NameExpr.class)) {
            if (!Evidence.before(use, execution) || JdbcReceivers.origin(use, owner) != statement) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator alias && alias.getInitializer().orElse(null) == use) {
                continue;
            }
            if (!(parent instanceof MethodCallExpr call) || call.getScope().orElse(null) != use) {
                // Передача statement в другой метод может пополнить пакет.
                return false;
            }
            boolean repeated = Nodes.enclosingLoop(call).isPresent() || Nodes.isInNestedScope(call, owner);
            if (call.getNameAsString().equals("addBatch")) {
                added = repeated ? 2 : added + 1;
            } else if (RESETS.contains(call.getNameAsString()) && !repeated
                    && !Branches.isConditionalBefore(call, execution)) {
                added = 0;
            }
        }
        return added <= 1;
    }
}

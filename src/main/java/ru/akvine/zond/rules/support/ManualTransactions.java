package ru.akvine.zond.rules.support;

import com.github.javaparser.Position;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.hibernate.OrmCalls;
import ru.akvine.zond.rules.support.hibernate.QuerySession;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Границы ручной транзакции в пределах одного метода. У разных соединений отдельное состояние. */
public final class ManualTransactions {
    private static final String TEST_TRANSACTION = "<TestTransaction>";
    private static final Set<String> BOUNDARIES = Set.of(
            "setAutoCommit", "begin", "beginTransaction", "getTransaction", "createTransaction",
            "commit", "rollback", "close");
    private static final Set<String> MANAGERS = Set.of(
            "PlatformTransactionManager", "TransactionManager", "JpaTransactionManager",
            "DataSourceTransactionManager", "JdbcTransactionManager");
    private static final Set<String> TRANSACTIONS = Set.of("EntityTransaction", "UserTransaction", "Transaction");

    public enum State {
        ACTIVE, POSSIBLE, INACTIVE
    }

    public record Boundary(MethodCallExpr site, String receiver, boolean start, Node persistenceContext) {
        public Boundary(MethodCallExpr site, String receiver, boolean start) {
            this(site, receiver, start, null);
        }
    }

    private ManualTransactions() {
    }

    public static List<Boundary> collect(List<Node> sites, boolean test) {
        List<Boundary> boundaries = new ArrayList<>();
        boolean started = false;
        for (Node node : sites) {
            if (!(node instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
                continue;
            }
            String name = call.getNameAsString();
            if (test && (name.equals("start") || name.equals("end"))
                    && TestTransactions.controlsTransaction(call) && !CodeContexts.isDeferred(call)) {
                boundaries.add(new Boundary(call, TEST_TRANSACTION, name.equals("start")));
                continue;
            }
            if (!BOUNDARIES.contains(name) || CodeContexts.isDeferred(call)) {
                continue;
            }
            Expression scope = Nodes.unwrap(call.getScope().get());
            boolean start = starts(call, scope);
            if (start || (started || scope.isMethodCallExpr()) && ends(call)) {
                Expression receiver = receiver(scope);
                Node context = receiver instanceof MethodCallExpr factory
                        ? OrmCalls.session(factory) : OrmCalls.session(call);
                String key = context != null ? context.getBegin().map(Object::toString).orElse(receiver.toString())
                        : receiver.toString().replaceFirst("^this\\.", "");
                boundaries.add(new Boundary(call, key, start, context));
                started |= start;
            }
        }
        if (!started && !test) {
            return List.of();
        }
        // В s.beginTransaction().commit() внешний вызов появляется в AST первым, выполняется последним.
        boundaries.sort(Comparator.comparing(event -> event.site().getEnd().orElse(Position.HOME)));
        return List.copyOf(boundaries);
    }

    private static Expression receiver(Expression value) {
        Expression current = value;
        for (int step = 0; step < 8; step++) {
            Expression initial = LocalTypes.stableLocal(current)
                    .flatMap(VariableDeclarator::getInitializer).map(Nodes::unwrap).orElse(null);
            if (initial == null || !initial.isNameExpr() && !initial.isFieldAccessExpr()
                    && !(initial instanceof MethodCallExpr call && transactionFactory(call))) {
                break;
            }
            current = initial;
        }
        return current;
    }

    private static boolean transactionFactory(MethodCallExpr call) {
        String name = call.getNameAsString();
        return call.getArguments().isEmpty() && (name.equals("getTransaction") || name.equals("beginTransaction"));
    }

    private static Node contextOf(Node operation) {
        if (!(operation instanceof MethodCallExpr call)) {
            return null;
        }
        MethodCallExpr source = DaoApi.jpaExecution(call.getNameAsString()) ? QuerySession.factory(call).orElse(call) : call;
        return OrmCalls.session(source);
    }

    public static State at(Node operation, List<Boundary> boundaries) {
        return at(operation, boundaries, false);
    }

    public static State at(Node operation, List<Boundary> boundaries, boolean test) {
        if (boundaries.isEmpty() || operation.getBegin().isEmpty()) {
            return test ? State.ACTIVE : State.INACTIVE;
        }
        Node context = boundaries.stream().anyMatch(event -> event.persistenceContext() != null)
                ? contextOf(operation) : null;
        Map<String, State> states = new HashMap<>();
        if (test) {
            states.put(TEST_TRANSACTION, State.ACTIVE);
        }
        for (Boundary boundary : boundaries) {
            if (context != null && boundary.persistenceContext() != null && boundary.persistenceContext() != context) {
                continue;
            }
            MethodCallExpr event = boundary.site();
            if (event.getEnd().isEmpty() || !event.getEnd().get().isBefore(operation.getBegin().get())
                    || Branches.areExclusive(event, operation)) {
                continue;
            }
            if (Branches.isConditionalBefore(event, operation)) {
                if (boundary.start() || states.containsKey(boundary.receiver())) {
                    states.put(boundary.receiver(), State.POSSIBLE);
                }
            } else if (boundary.start()) {
                states.put(boundary.receiver(), State.ACTIVE);
            } else {
                states.remove(boundary.receiver());
            }
        }
        if (states.containsValue(State.ACTIVE)) {
            return State.ACTIVE;
        }
        return states.isEmpty() ? State.INACTIVE : State.POSSIBLE;
    }

    private static boolean starts(MethodCallExpr call, Expression scope) {
        return switch (call.getNameAsString()) {
            case "setAutoCommit" -> autoCommit(call, false);
            case "beginTransaction", "createTransaction" -> true;
            case "getTransaction" -> !call.getArguments().isEmpty()
                    && LocalTypes.isAnyOf(scope, MANAGERS, () -> MethodCalls.receiverName(scope).endsWith("Manager"));
            case "begin" -> scope instanceof MethodCallExpr factory && transactionFactory(factory)
                    || LocalTypes.isAnyOf(scope, TRANSACTIONS, () -> {
                String name = MethodCalls.receiverName(scope);
                return name.equalsIgnoreCase("tx") || name.endsWith("Transaction") || name.equals("transaction");
            });
            default -> false;
        };
    }

    private static boolean ends(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "setAutoCommit" -> autoCommit(call, true);
            case "commit", "close" -> true;
            case "rollback" -> call.getArguments().isEmpty()
                    || call.getScope().flatMap(LocalTypes::typeOf).filter(MANAGERS::contains).isPresent();
            default -> false;
        };
    }

    private static boolean autoCommit(MethodCallExpr call, boolean enabled) {
        return call.getArguments().size() == 1 && call.getArgument(0).isBooleanLiteralExpr()
                && call.getArgument(0).asBooleanLiteralExpr().getValue() == enabled;
    }
}

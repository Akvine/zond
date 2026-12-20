package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayList;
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

    public record Boundary(MethodCallExpr site, String receiver, boolean start) {}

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
            String receiver = scope.toString().replaceFirst("^this\\.", "");
            boolean start = starts(call, scope);
            if (start || started && ends(call)) {
                boundaries.add(new Boundary(call, receiver, start));
                started |= start;
            }
        }
        return List.copyOf(boundaries);
    }

    public static State at(Node operation, List<Boundary> boundaries) {
        return at(operation, boundaries, false);
    }

    public static State at(Node operation, List<Boundary> boundaries, boolean test) {
        if (boundaries.isEmpty() || operation.getBegin().isEmpty()) {
            return test ? State.ACTIVE : State.INACTIVE;
        }
        Map<String, State> states = new HashMap<>();
        if (test) {
            states.put(TEST_TRANSACTION, State.ACTIVE);
        }
        for (Boundary boundary : boundaries) {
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
            case "begin" -> LocalTypes.isAnyOf(scope, TRANSACTIONS, () -> {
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

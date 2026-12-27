package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;

import java.util.Set;

/** Идентичность JDBC-объекта в точке вызова. Псевдоним хранит прежнее значение после переназначения переменной. */
public final class JdbcReceivers {
    private static final Set<String> STATEMENTS = Set.of("Statement", "PreparedStatement", "CallableStatement");
    private static final Set<String> CONNECTIONS = Set.of("Connection");
    private static final int MAX_ALIASES = 12;

    private JdbcReceivers() {
    }

    public static boolean connection(Expression scope) {
        String type = LocalTypes.typeOf(scope).orElse("");
        if (CONNECTIONS.contains(type)) {
            return contract(scope, type, "java.sql.Connection");
        }
        return LocalTypes.isAnyOf(scope, CONNECTIONS, () -> {
            String name = MethodCalls.receiverName(scope);
            return name.equalsIgnoreCase("conn") || name.endsWith("Connection") || name.equals("connection");
        });
    }

    public static boolean statement(Expression scope) {
        String type = LocalTypes.typeOf(scope).orElse("");
        if (STATEMENTS.contains(type)) {
            return contract(scope, type, "java.sql." + type);
        }
        return LocalTypes.isAnyOf(scope, STATEMENTS, () -> {
            String name = MethodCalls.receiverName(scope);
            return name.equals("ps") || name.equals("stmt") || name.equals("statement") || name.endsWith("Statement");
        });
    }

    public static boolean contract(Expression scope, String name, String owner) {
        return LibraryTypes.compatible(scope, name, owner);
    }

    public static Node receiver(MethodCallExpr call, Node owner) {
        return call.getScope().map(scope -> origin(scope, owner)).orElse(null);
    }

    public static Node origin(Expression value, Node owner) {
        return new Scope(owner).origin(value);
    }

    /** На весь метод нужен максимум один расчёт достигающих определений. Неизменные ссылки разрешаются без него. */
    public static final class Scope {
        private final Node owner;
        private ReachingDefinitions assignments;

        public Scope(Node owner) {
            this.owner = owner;
        }

        public Node receiver(MethodCallExpr call) {
            return call.getScope().map(this::origin).orElse(null);
        }

        public Node origin(Expression value) {
            Expression current = value;
            for (int step = 0; step < MAX_ALIASES; step++) {
                current = Nodes.unwrap(current);
                if (current.isMethodCallExpr() || current.isObjectCreationExpr()) {
                    return current;
                }
                if (current.isCastExpr()) {
                    current = current.asCastExpr().getExpression();
                    continue;
                }
                Node declared = LocalTypes.findDeclaration(current).orElse(null);
                if (!(current instanceof NameExpr name)) {
                    return declared;
                }
                Node origin = definition(name, declared);
                Expression initial = valueOf(origin);
                if (initial == null || !initial.isNameExpr() && !initial.isFieldAccessExpr() && !initial.isCastExpr()) {
                    return origin;
                }
                current = initial;
            }
            return null;
        }

        private Node definition(NameExpr name, Node declared) {
            if (declared != null && !ConstantValues.isReassigned(declared)) {
                return declared;
            }
            if (assignments == null) {
                assignments = ReachingDefinitions.of(owner);
            }
            Set<Node> values = assignments.definitionsOf(name).orElse(Set.of());
            if (values.size() > 1) {
                return null;
            }
            return values.isEmpty() ? declared : values.iterator().next();
        }
    }

    public static Expression valueOf(Node origin) {
        if (origin instanceof VariableDeclarator variable) {
            return variable.getInitializer().map(Nodes::unwrap).orElse(null);
        }
        if (origin instanceof AssignExpr assignment) {
            return Nodes.unwrap(assignment.getValue());
        }
        return origin instanceof Expression expression ? expression : null;
    }
}

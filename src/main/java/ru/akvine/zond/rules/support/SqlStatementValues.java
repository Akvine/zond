package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** Локальная история setter-ов PreparedStatement и JPA Query. Изменения после выполнения
 * не влияют на уже сделанное чтение. Внешнему коду не приписывается сохранение параметров. */
public final class SqlStatementValues {
    private static final Set<String> EXECUTIONS = Set.of("execute", "executeQuery", "executeUpdate", "executeLargeUpdate",
            "getResultList", "getResultStream", "getSingleResult", "getSingleResultOrNull", "list", "stream", "uniqueResult");
    private static final Set<String> CHAIN = Set.of("setParameter", "setParameterList", "setFirstResult",
            "setMaxResults", "setHint",
            "setReadOnly", "setFetchSize", "setTimeout", "setLockMode");
    private final MethodCallExpr statement;
    private final SqlParameterBinding parameter;
    private final JdbcPositionCounter positions = new JdbcPositionCounter();

    public SqlStatementValues(MethodCallExpr statement, SqlParameterBinding parameter) {
        this.statement = statement;
        this.parameter = parameter;
    }

    public List<SqlParameterBinding.Use> values() {
        Node root = Nodes.enclosingCallable(statement).orElse(null);
        if (root == null || statement.getEnd().isEmpty()) {
            return List.of();
        }
        List<MethodCallExpr> history = new ArrayList<>();
        for (MethodCallExpr call : root.findAll(MethodCallExpr.class)) {
            if (call.getEnd().isEmpty() || !call.getEnd().get().isAfter(statement.getEnd().get())
                    || !call.getScope().map(this::sameStatement).orElse(false)) {
                continue;
            }
            if (history.size() >= 128 || Nodes.isInNestedScope(call, root)) {
                return List.of();
            }
            history.add(call);
        }
        history.sort(Comparator.comparing(call -> call.getEnd().orElseThrow()));
        QuerySettingHistory settings = new QuerySettingHistory(statement);
        for (MethodCallExpr call : history) {
            String name = call.getNameAsString();
            if (EXECUTIONS.contains(name) && call.getArguments().isEmpty()) {
                settings.add(call, QuerySettingHistory.Action.EXECUTE);
            } else if (name.equals("clearParameters")) {
                settings.add(call, QuerySettingHistory.Action.CLEAR);
            } else if (name.startsWith("set") && call.getArguments().size() >= 2
                    && (name.equals("setParameter") || name.equals("setParameterList") || !CHAIN.contains(name))) {
                Boolean selected = matches(call.getArgument(0));
                if (selected == null) {
                    settings.add(call, QuerySettingHistory.Action.CLEAR);
                } else if (selected) {
                    settings.add(call, acceptsValue(call) ? QuerySettingHistory.Action.SET : QuerySettingHistory.Action.CLEAR);
                }
            }
        }
        List<SqlParameterBinding.Use> uses = new ArrayList<>();
        for (QuerySettingHistory.Use use : settings.uses()) {
            if (!escapes(root, use.setting(), use.execution(), use.carried())) {
                uses.add(new SqlParameterBinding.Use(use.setting().getArgument(1), use.execution()));
            }
        }
        return uses;
    }

    public Expression setter(LambdaExpr setter) {
        if (setter.getParameters().size() != 1) {
            return null;
        }
        Expression value = null;
        for (NameExpr use : setter.getBody().findAll(NameExpr.class)) {
            if (LocalTypes.findDeclaration(use).orElse(null) != setter.getParameter(0)) {
                continue;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call) || call.getScope().orElse(null) != use
                    || call.getParentNode().orElse(null) != setter.getBody()
                    && call.getParentNode().flatMap(Node::getParentNode).orElse(null) != setter.getBody()) {
                return null;
            }
            if (call.getNameAsString().equals("clearParameters")) {
                value = null;
            } else if (call.getArguments().size() >= 2 && call.getNameAsString().startsWith("set")) {
                Boolean selected = matches(call.getArgument(0));
                if (selected == null) {
                    return null;
                }
                if (selected) {
                    value = acceptsValue(call) ? call.getArgument(1) : null;
                }
            }
        }
        return value;
    }

    public static boolean acceptsValue(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "setString", "setNString", "setObject", "setParameter", "setParameterList", "setInt", "setLong",
                    "setShort",
                    "setByte", "setBigDecimal" -> true;
            default -> false;
        };
    }

    public Boolean matches(Expression selector) {
        if (!parameter.key().isEmpty()) {
            Object value = ConstantValues.evaluate(selector).orElse(null);
            return value instanceof String name ? parameter.key().equals(name) : null;
        }
        Long number = ConstantOperations.number(selector);
        if (number == null) {
            number = positions.position(selector).orElse(null);
        }
        return number == null ? null : number == parameter.index() + 1L;
    }

    public boolean sameStatement(Expression receiver) {
        Expression current = LocalTypes.initialExpression(receiver);
        for (int step = 0; step < 24 && current instanceof MethodCallExpr call; step++) {
            if (call == statement) {
                return true;
            }
            if (call.getScope().isEmpty() || !CHAIN.contains(call.getNameAsString())) {
                return false;
            }
            current = LocalTypes.initialExpression(call.getScope().get());
        }
        return false;
    }

    public boolean escapes(Node root, MethodCallExpr assignment, MethodCallExpr terminal, boolean carried) {
        for (NameExpr use : root.findAll(NameExpr.class)) {
            if (use.getBegin().isEmpty() || !sameStatement(use)) {
                continue;
            }
            boolean after = use.getBegin().get().isAfter(assignment.getEnd().orElseThrow());
            boolean before = use.getBegin().get().isBefore(terminal.getEnd().orElseThrow());
            if (carried ? !(after || before) : !(after && before)) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator alias && !ConstantValues.isReassigned(alias)
                    || parent instanceof MethodCallExpr call && call.getScope().orElse(null) == use) {
                continue;
            }
            return true;
        }
        return false;
    }
}

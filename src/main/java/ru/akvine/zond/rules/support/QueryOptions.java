package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import ru.akvine.zond.models.SourceFile;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Ограничения на том же объекте запроса. Размер чтения драйвера и начальная позиция число строк не ограничивают. */
public final class QueryOptions {
    private static final Set<String> LIMITS = Set.of("setMaxResults", "maxResults", "setMaxRows", "withMaxRows");
    private final Supplier<List<MethodCallExpr>> calls;
    private final Map<Node, LocalDefinitions> definitions = new IdentityHashMap<>();
    private Map<Node, List<MethodCallExpr>> limits;

    public QueryOptions(SourceFile source) {
        this.calls = () -> source.nodesOf(MethodCallExpr.class);
    }

    public QueryOptions(MethodDeclaration method) {
        this.calls = () -> method.findAll(MethodCallExpr.class);
    }

    public Expression value(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (!value.isNameExpr()) {
            return value;
        }
        Node scope = Nodes.enclosingCallable(value).orElse(null);
        return scope == null ? LocalTypes.initialExpression(value)
                : definitions.computeIfAbsent(scope, LocalDefinitions::new).source(value);
    }

    public static boolean limit(MethodCallExpr setting) {
        return LIMITS.contains(setting.getNameAsString()) && setting.getArguments().size() == 1;
    }

    public static boolean bounded(MethodCallExpr setting) {
        Object value = ConstantValues.evaluate(setting.getArgument(0)).orElse(null);
        if (!(value instanceof Long size)) {
            return true;
        }
        return size < Integer.MAX_VALUE && (setting.getNameAsString().equals("setMaxRows") ? size > 0 : size >= 0);
    }

    public Node root(Expression expression) {
        Expression current = value(expression);
        for (int step = 0; step < 20 && current instanceof MethodCallExpr call; step++) {
            if (call.getScope().isEmpty() || !DaoApi.option(call.getNameAsString())
                    && !DaoApi.jpaBinding(call.getNameAsString()) && !JdbcClientCall.step(call.getNameAsString())) {
                break;
            }
            current = value(call.getScope().orElseThrow());
        }
        return template(current);
    }

    /** Клиент и NamedParameterJdbcTemplate могут использовать один и тот же экземпляр обычного шаблона. */
    public Node template(Expression expression) {
        Expression current = value(expression);
        for (int step = 0; step < 4; step++) {
            if (current instanceof MethodCallExpr call && call.getNameAsString().equals("create")
                    && call.getArguments().size() == 1 && JdbcClientCall.client(call)) {
                current = value(call.getArgument(0));
            } else if (current instanceof ObjectCreationExpr wrapper && wrapper.getArguments().size() == 1
                    && wrapper.getType().getNameAsString().equals("NamedParameterJdbcTemplate")
                    && LibraryTypes.compatible(wrapper.getType(), "org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate")) {
                current = value(wrapper.getArgument(0));
            } else {
                break;
            }
        }
        return LocalTypes.findDeclaration(current).orElse(current);
    }

    public Map<Node, List<MethodCallExpr>> limits() {
        if (limits != null) {
            return limits;
        }
        limits = new IdentityHashMap<>();
        for (MethodCallExpr call : calls.get()) {
            if (limit(call) && call.getScope().isPresent() && !ConstantValues.isUnreachable(call, null)) {
                Node target = root(call.getScope().orElseThrow());
                limits.computeIfAbsent(target, ignored -> new ArrayList<>()).add(call);
            }
        }
        return limits;
    }

    public QueryRead result(MethodCallExpr read, QueryWindow window, JdbcClientCall client) {
        if (window == null) {
            return null;
        }
        MethodCallExpr setting = effective(read, client);
        boolean zero = setting != null && zeroJdbcLimit(setting);
        QueryWindow volume = setting != null && bounded(setting) ? QueryWindow.RESTRICTED : window;
        return new QueryRead(read, volume, QueryRead.Source.DIRECT, null, zero);
    }

    /** JDBC Statement и JdbcTemplate до Spring 7 принимают ноль как отсутствие ограничения. */
    public static boolean zeroJdbcLimit(MethodCallExpr setting) {
        return setting.getNameAsString().equals("setMaxRows") && setting.getArguments().size() == 1
                && ConstantValues.evaluate(setting.getArgument(0)).filter(Long.valueOf(0)::equals).isPresent()
                && setting.getScope().filter(JdbcBatches::hasSpringContract).isPresent();
    }

    public MethodCallExpr effective(MethodCallExpr read, JdbcClientCall client) {
        if (read.getScope().isEmpty() || limits().isEmpty()) {
            return null;
        }
        if (client == null || client.sql() == null) {
            return latest(root(read.getScope().orElseThrow()), read);
        }
        MethodCallExpr setting = latest(client.sql(), read);
        return setting == null ? latest(template(client.sql().getScope().orElseThrow()), read) : setting;
    }

    public MethodCallExpr latest(Node receiver, MethodCallExpr read) {
        List<MethodCallExpr> settings = limits().get(receiver);
        if (settings == null) {
            return null;
        }
        MethodCallExpr last = null;
        for (MethodCallExpr setting : settings) {
            if (setting.getEnd().isEmpty() || read.getName().getBegin().isEmpty()
                    || !setting.getEnd().get().isBefore(read.getName().getBegin().get())
                    || SharedState.execution(setting) != SharedState.execution(read)
                    || last != null && !setting.getEnd().get().isAfter(last.getEnd().orElseThrow())) {
                continue;
            }
            // Условный сброс предела может вновь открыть всю выборку.
            boolean reset = !bounded(setting) && (!zeroJdbcLimit(setting) || last != null && bounded(last));
            if (Nodes.isInside(setting, read) || dominates(setting, read) || reset) {
                last = setting;
            }
        }
        return last;
    }

    public static boolean dominates(MethodCallExpr setting, MethodCallExpr read) {
        Node node = setting;
        while (node.getParentNode().orElse(null) instanceof MethodCallExpr outer && outer.getScope().orElse(null) == node) {
            node = outer;
        }
        if (node.getParentNode().orElse(null) instanceof VariableDeclarator local
                && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr declaration) {
            node = declaration;
        }
        return node.getParentNode().orElse(null) instanceof ExpressionStmt statement
                && statement.getParentNode().orElse(null) instanceof BlockStmt block && Nodes.isInside(read, block);
    }
}

package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.BatchArgument;
import ru.akvine.zond.rules.support.BatchStreams;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DaoApi;
import ru.akvine.zond.rules.support.DatabaseExecution;
import ru.akvine.zond.rules.support.DatabaseIterations;
import ru.akvine.zond.rules.support.DatabasePartitions;
import ru.akvine.zond.rules.support.JdbcBatches;
import ru.akvine.zond.rules.support.JdbcBindings;
import ru.akvine.zond.rules.support.JdbcClientCall;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.QueryTexts;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** Связывает текущий пакет с IN в фактически выполняемом запросе. Обход идёт от выполнения к созданию. */
public final class BatchQueries {
    private static final int MAX_STEPS = 20;
    private static final Set<String> COLLECTION_RESULTS = Set.of("List", "Set", "Collection", "Stream", "Result");
    private static final Set<String> BUILDERS = Set.of("list", "fetch", "getResultList", "stream", "getResultStream");

    private BatchQueries() {
    }

    public static boolean covers(MethodCallExpr terminal, CallGraph graph) {
        String method = terminal.getNameAsString();
        if (terminal.getScope().isEmpty() || !DaoApi.jpaExecution(method) && !BUILDERS.contains(method)
                && !JdbcClientCall.result(method) && !DaoApi.templateMethod(method)) {
            return false;
        }
        Predicate<Expression> source = DatabasePartitions.sourceOf(terminal);
        if (source == null) {
            return false;
        }
        Expression scope = Nodes.unwrap(terminal.getScope().get());
        if (BUILDERS.contains(method) && scope instanceof MethodCallExpr where && where.getNameAsString().equals("where")) {
            return whereIn(terminal, where, graph, source);
        }
        if (!DatabaseExecution.executes(terminal)) {
            return false;
        }
        JdbcClientCall client = JdbcClientCall.of(terminal);
        if (client != null && client.sql() != null) {
            JdbcBindings values = JdbcBindings.at(client, terminal);
            return values != null && jdbc(client.sql().getArgument(0), values.named(), source);
        }
        if (DaoApi.templateMethod(method) && terminal.getArguments().size() >= 2 && JdbcBatches.isNamedTemplate(scope)) {
            Map<String, Expression> named = new HashMap<>();
            return JdbcBindings.read(named, terminal.getArgument(1)) && jdbc(terminal.getArgument(0), named, source);
        }
        List<MethodCallExpr> bindings = new ArrayList<>();
        if (scope instanceof NameExpr name) {
            VariableDeclarator query = LocalTypes.stableLocal(name).orElse(null);
            if (query == null || !localBindings(query, terminal, bindings)) {
                return false;
            }
            scope = query.getInitializer().map(Nodes::unwrap).orElse(null);
        }
        for (int step = 0; step < MAX_STEPS && scope instanceof MethodCallExpr call; step++) {
            String name = call.getNameAsString();
            if (DaoApi.jpaBinding(name)) {
                bindings.add(call);
            } else if (!DaoApi.option(name)) {
                if (!DaoApi.accepts(name) || !name.startsWith("create") || call.getArguments().isEmpty()) {
                    return false;
                }
                return ConstantValues.evaluate(call.getArgument(0)).filter(String.class::isInstance)
                        .map(String.class::cast).filter(sql -> usesBatch(sql, bindings, source)).isPresent();
            }
            scope = call.getScope().map(Nodes::unwrap).orElse(null);
        }
        return false;
    }

    /** Отдельные setParameter в том же блоке. При ветвлении или передаче объекта наружу вывод не делаем. */
    public static boolean localBindings(VariableDeclarator query, MethodCallExpr terminal, List<MethodCallExpr> bindings) {
        Statement use = terminal.findAncestor(Statement.class).orElse(null);
        if (use == null || !(use.getParentNode().orElse(null) instanceof BlockStmt block)) {
            return false;
        }
        int index = block.getStatements().indexOf(use);
        for (int step = 0; step < MAX_STEPS && --index >= 0; step++) {
            Statement statement = block.getStatement(index);
            if (Nodes.isInside(query, statement)) {
                return true;
            }
            if (statement.isExpressionStmt() && statement.asExpressionStmt().getExpression() instanceof MethodCallExpr call
                    && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == query
                    && (DaoApi.jpaBinding(call.getNameAsString()) || DaoApi.option(call.getNameAsString()))) {
                if (DaoApi.jpaBinding(call.getNameAsString())) {
                    bindings.add(call);
                }
            } else if (statement.findFirst(NameExpr.class,
                    name -> LocalTypes.findDeclaration(name).orElse(null) == query).isPresent()) {
                return false;
            }
        }
        return false;
    }

    public static boolean usesBatch(String sql, List<MethodCallExpr> bindings, Predicate<Expression> source) {
        Set<String> seen = new HashSet<>();
        Set<String> batches = new HashSet<>();
        for (MethodCallExpr binding : bindings) {
            if (binding.getArguments().size() < 2) {
                return false;
            }
            Object key = ConstantValues.evaluate(binding.getArgument(0)).orElse(null);
            if (!(key instanceof String || key instanceof Number)) {
                return false;
            }
            String parameter = key instanceof String ? ":" + key : "?" + key;
            if (seen.add(parameter) && BatchArgument.matches(binding.getArgument(1), source, BatchStreams::materialization)) {
                batches.add(parameter);
            }
        }
        return inClause(sql, batches);
    }

    public static boolean jdbc(Expression statement, Map<String, Expression> named, Predicate<Expression> source) {
        Set<String> batches = new HashSet<>();
        for (Map.Entry<String, Expression> entry : named.entrySet()) {
            if (BatchArgument.matches(entry.getValue(), source, BatchStreams::materialization)) {
                batches.add(":" + entry.getKey());
            }
        }
        return !batches.isEmpty() && QueryTexts.constant(statement).filter(sql -> inClause(sql, batches)).isPresent();
    }

    public static boolean inClause(String sql, Set<String> batches) {
        if (batches.isEmpty()) {
            return false;
        }
        SqlTokens tokens = SqlTokens.parse(sql);
        for (int index = 0; index < tokens.size(); index++) {
            if (!tokens.is(index, "in") || tokens.is(index - 1, "not")) {
                continue;
            }
            int value = index + 1;
            if (tokens.is(value, "(")) {
                if (!tokens.is(value + 2, ")")) {
                    continue;
                }
                value++;
            }
            if (tokens.has(value)) {
                SqlTokens.Token token = tokens.tokens().get(value);
                if (batches.contains(sql.substring(token.start(), token.end()))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Пользовательский конструктор запроса. Для методов без доступного тела совпадения имени недостаточно. */
    public static boolean whereIn(MethodCallExpr terminal, MethodCallExpr where, CallGraph graph,
                                  Predicate<Expression> source) {
        if (where.getArguments().size() != 1 || !(Nodes.unwrap(where.getArgument(0)) instanceof MethodCallExpr in)
                || !in.getNameAsString().equals("in") || in.getArguments().isEmpty()
                || !BatchArgument.matches(in.getArgument(in.getArguments().size() - 1), source)
                || !consumesLastParameter(in, graph) || !consumesLastParameter(where, graph)) {
            return false;
        }
        List<MethodDeclaration> targets = graph.targetsOf(terminal);
        if (targets.isEmpty()) {
            return false;
        }
        for (MethodDeclaration target : targets) {
            if (target.getBody().isEmpty() || !COLLECTION_RESULTS.contains(LocalTypes.typeName(target.getType()))) {
                return false;
            }
            for (Node node : graph.operations().sitesOf(target)) {
                if (node instanceof MethodCallExpr call && (graph.operations().repositoryAccess(call)
                        || DatabaseIterations.repeatedSql(call, graph.operations())) && DatabaseIterations.overData(call)) {
                    return false;
                }
            }
        }
        return true;
    }

    public static boolean consumesLastParameter(MethodCallExpr call, CallGraph graph) {
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (targets.isEmpty()) {
            return false;
        }
        for (MethodDeclaration method : targets) {
            if (method.getBody().isEmpty() || method.getParameters().size() != call.getArguments().size()) {
                return false;
            }
            Parameter last = method.getParameter(method.getParameters().size() - 1);
            if (method.getBody().get().findFirst(NameExpr.class,
                    name -> LocalTypes.findDeclaration(name).orElse(null) == last).isEmpty()) {
                return false;
            }
        }
        return true;
    }
}

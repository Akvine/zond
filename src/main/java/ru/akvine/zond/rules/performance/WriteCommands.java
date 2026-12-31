package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.DatabaseExecution;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.JdbcBatches;
import ru.akvine.zond.rules.support.JdbcClientCall;
import ru.akvine.zond.rules.support.JdbcReceivers;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.QueryFragments;
import ru.akvine.zond.rules.support.QueryVariants;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Отправка записи, изменение управляемой сущности и настройка будущей команды имеют разную стоимость. */
public final class WriteCommands {
    private static final Set<String> QUERY = Set.of("Query", "TypedQuery", "NativeQuery", "MutationQuery");
    private static final Set<String> DML = Set.of("insert", "update", "delete", "merge", "replace", "upsert");
    private static final Set<String> ENTITY_MANAGER = Set.of("persist", "merge", "remove");
    private static final Set<String> CHANGES = Set.of("persist", "merge", "remove", "save", "update", "delete", "saveOrUpdate");
    private static final Pattern MANAGER = Pattern.compile("^(em|session)$|.*entitymanager.*", Pattern.CASE_INSENSITIVE);

    public enum Kind {
        TEMPLATE, STATEMENT, QUERY, MANAGED, BATCH, UNIT_SIZE, FORWARDED
    }

    private final CallGraph graph;
    private final WriteBatches batches = new WriteBatches();

    public WriteCommands(CallGraph graph) {
        this.graph = graph;
    }

    public static boolean candidate(MethodCallExpr call) {
        String name = call.getNameAsString();
        return call.getScope().isPresent() && (CHANGES.contains(name) || switch (name) {
            case "execute", "executeUpdate", "executeLargeUpdate", "executeBatch", "executeLargeBatch", "batchUpdate" -> true;
            default -> false;
        });
    }

    public Kind command(MethodCallExpr call) {
        Expression receiver = Nodes.unwrap(call.getScope().orElseThrow());
        String name = call.getNameAsString();
        if (Evidence.named(call, "executeBatch", "executeLargeBatch", "batchUpdate")) {
            return batches.singleton(call) ? Kind.BATCH : null;
        }
        if (name.equals("update") && (JdbcBatches.isJdbcTemplate(receiver) || JdbcClientCall.of(call) != null)) {
            return Kind.TEMPLATE;
        }
        if (CHANGES.contains(name)) {
            return managed(receiver, name) ? Kind.MANAGED : null;
        }
        if (name.equals("execute")) {
            if (JdbcBatches.isJdbcTemplate(receiver)) {
                return call.getArguments().size() == 1 && mutation(call.getArgument(0)) ? Kind.TEMPLATE : null;
            }
            if (!statement(receiver)) {
                return null;
            }
            if (mutationOf(call, receiver)) {
                return Kind.STATEMENT;
            }
            return call.getArguments().isEmpty() && LocalTypes.aliasRoot(receiver).orElse(null) instanceof Parameter
                    ? Kind.FORWARDED : null;
        }
        if (statement(receiver)) {
            return Kind.STATEMENT;
        }
        if (!name.equals("executeUpdate")) {
            return null;
        }
        String type = LocalTypes.typeOf(receiver).orElse("");
        boolean query = QUERY.contains(type) && (persistence(receiver, type)
                || JdbcReceivers.contract(receiver, type, "org.hibernate.query." + type));
        return query || receiver instanceof MethodCallExpr && DatabaseExecution.executes(call) ? Kind.QUERY : null;
    }

    public static boolean managed(Expression scope, String operation) {
        String type = LocalTypes.typeOf(scope).orElse("");
        if (type.equals("EntityManager")) {
            return ENTITY_MANAGER.contains(operation) && persistence(scope, type);
        }
        if (type.equals("Session")) {
            return JdbcReceivers.contract(scope, type, "org.hibernate.Session");
        }
        return type.isEmpty() && ENTITY_MANAGER.contains(operation) && MANAGER.matcher(MethodCalls.receiverName(scope)).matches();
    }

    public static boolean manager(Expression scope) {
        Expression receiver = LocalTypes.initialExpression(scope);
        if (receiver instanceof MethodCallExpr call && call.getNameAsString().equals("unwrap")
                && call.getArguments().size() == 1 && call.getArgument(0).isClassExpr()
                && LocalTypes.typeName(call.getArgument(0).asClassExpr().getType()).equals("Session")
                && call.getScope().filter(source -> managed(source, "persist")).isPresent()) {
            return true;
        }
        return managed(scope, "persist");
    }

    public static boolean persistence(Expression scope, String type) {
        return JdbcReceivers.contract(scope, type, "jakarta.persistence." + type)
                || JdbcReceivers.contract(scope, type, "javax.persistence." + type);
    }

    public static boolean statement(Expression receiver) {
        if (JdbcReceivers.statement(receiver)) {
            return true;
        }
        if (receiver instanceof MethodCallExpr factory && Evidence.named(factory, "prepareStatement", "createStatement", "prepareCall")) {
            return factory.getScope().filter(JdbcReceivers::connection).isPresent();
        }
        return enclosingJdbc(receiver) != null;
    }

    public static MethodCallExpr enclosingJdbc(Expression receiver) {
        Node origin = LocalTypes.aliasRoot(receiver).orElse(null);
        if (!(origin instanceof Parameter parameter)
                || !(parameter.getParentNode().orElse(null) instanceof LambdaExpr lambda)) {
            return null;
        }
        Node scope = lambda;
        while (scope.getParentNode().orElse(null) instanceof Expression wrapper && (wrapper.isCastExpr() || wrapper.isEnclosedExpr())) {
            scope = wrapper;
        }
        return scope.getParentNode().orElse(null) instanceof MethodCallExpr jdbc
                && jdbc.getNameAsString().equals("execute") && jdbc.getScope().filter(JdbcBatches::isJdbcTemplate).isPresent()
                && jdbc.getArguments().size() == 2 ? jdbc : null;
    }

    public boolean mutationOf(MethodCallExpr call, Expression receiver) {
        if (!call.getArguments().isEmpty()) {
            return mutation(call.getArgument(0));
        }
        MethodCallExpr callback = enclosingJdbc(receiver);
        return callback != null ? mutation(callback.getArgument(0)) : preparedWrite(receiver);
    }

    public static boolean preparedWrite(Expression receiver) {
        Expression sql = LocalTypes.initialExpression(receiver);
        return sql instanceof MethodCallExpr factory && factory.getNameAsString().equals("prepareStatement")
                && !factory.getArguments().isEmpty() && mutation(factory.getArgument(0));
    }

    public record Input(Expression statement, RepeatedExecutions.Origin origin, int depth) {
    }

    /** Один и тот же помощник может принимать SELECT и UPDATE. Повтор и SQL должны принадлежать одному пути. */
    public Optional<RepeatedExecutions.Origin> forwarded(MethodCallExpr execution, RepeatedExecutions repeated) {
        Deque<Input> work = new ArrayDeque<>();
        work.add(new Input(execution.getScope().orElseThrow(), null, 0));
        int available = 64;
        while (!work.isEmpty()) {
            Input input = work.removeFirst();
            if (input.depth() >= 5 || !(LocalTypes.aliasRoot(input.statement()).orElse(null) instanceof Parameter parameter)
                    || !(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)) {
                continue;
            }
            int position = method.getParameters().indexOf(parameter);
            for (CallGraph.Call edge : graph.callsTo(method)) {
                if (--available < 0) {
                    return Optional.empty();
                }
                MethodCallExpr call = edge.site();
                if (position < 0 || position >= call.getArguments().size() || !RepeatedExecutions.active(call)) {
                    continue;
                }
                Expression argument = call.getArgument(position);
                RepeatedExecutions.Origin origin = input.origin();
                if (origin == null && repeated.repeated(call)) {
                    origin = new RepeatedExecutions.Origin(call, RepeatedExecutions.place(edge.caller()), graph.isExact(call));
                }
                if (!preparedWrite(argument)) {
                    work.addLast(new Input(argument, origin, input.depth() + 1));
                } else if (origin != null) {
                    return Optional.of(origin);
                } else {
                    Optional<RepeatedExecutions.Origin> caller = repeated.throughCaller(call);
                    if (caller.isPresent()) {
                        return caller;
                    }
                }
            }
        }
        return Optional.empty();
    }

    public static boolean mutation(Expression expression) {
        List<String> options = new QueryVariants(value -> QueryFragments.text("?")).atUse(expression);
        if (options.isEmpty()) {
            return false;
        }
        for (String option : options) {
            SqlTokens sql = SqlTokens.parse(option);
            if (!DML.contains(sql.symbol(sql.command()))) {
                return false;
            }
        }
        return true;
    }
}

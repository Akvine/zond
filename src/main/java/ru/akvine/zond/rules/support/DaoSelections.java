package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;

import java.util.Set;

/** Материализующие операции в DAO вне Spring Data. Поток, курсор и ResultSetExtractor имеют другой контракт. */
public final class DaoSelections {
    private static final Set<String> TEMPLATE = Set.of("query", "queryForList");
    private static final Set<String> LOAD = Set.of("load", "loadValue", "loadValues");
    private static final Set<String> STEPS = Set.of("query", "param", "params", "paramSource", "all", "condition",
            "properties", "property", "parameters", "parameter", "sort", "fetchPlan", "join", "firstResult",
            "maxResults", "lockMode", "hint", "hints", "accessConstraints", "readOnly", "cacheable");
    private final QueryOptions options;

    public DaoSelections(SourceFile source) {
        this.options = new QueryOptions(source);
    }

    public DaoSelections(MethodDeclaration method) {
        this.options = new QueryOptions(method);
    }

    public QueryRead inspect(MethodCallExpr call) {
        QueryRead read = analyze(call);
        if (read == null || read.window() == QueryWindow.RESTRICTED || ConstantValues.isUnreachable(call, null)
                || LazyPipeline.insideDormantCallback(call)) {
            return null;
        }
        return read;
    }

    /** Поток здесь уже материализуется в коллекцию выше по цепочке. */
    public QueryRead collectionInput(MethodCallExpr call) {
        if (call.getArguments().isEmpty() && call.getScope().isPresent()
                && Evidence.named(call, "getResultStream", "stream")) {
            QueryRead source = options.result(call, builder(call), null);
            return source != null && source.window() != QueryWindow.RESTRICTED ? source : null;
        }
        return inspect(call);
    }

    public QueryRead analyze(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return null;
        }
        String method = call.getNameAsString();
        QueryWindow volume;
        if (TEMPLATE.contains(method) && !call.getArguments().isEmpty()
                && call.getScope().filter(JdbcBatches::hasSpringContract).isPresent()) {
            if (method.equals("query") && !rowMapper(call)) {
                return null;
            }
            volume = SelectionVolume.at(call.getArgument(0));
        } else if (call.getArguments().isEmpty() && JdbcClientCall.materialized(method)) {
            JdbcClientCall client = JdbcClientCall.of(call, options::value);
            if (client != null && client.sql() != null) {
                return options.result(call, SelectionVolume.at(client.sql().getArgument(0)), client);
            }
            volume = method.equals("list") ? builder(call) : null;
        } else if (call.getArguments().isEmpty() && method.equals("getResultList")) {
            volume = builder(call);
        } else {
            return null;
        }
        return options.result(call, volume, null);
    }

    public static boolean rowMapper(MethodCallExpr call) {
        for (int i = 1; i < call.getArguments().size(); i++) {
            Expression argument = Nodes.unwrap(call.getArgument(i));
            if (argument.isLambdaExpr()) {
                if (argument.asLambdaExpr().getParameters().size() == 2) {
                    return true;
                }
                continue;
            }
            if (LocalTypes.typeOf(argument).filter(name -> name.endsWith("RowMapper")).isPresent()
                    || Types.isKindOf(argument, Set.of("org.springframework.jdbc.core.RowMapper")).orElse(false)) {
                return true;
            }
        }
        return false;
    }

    public QueryWindow builder(MethodCallExpr read) {
        Expression current = options.value(read.getScope().orElseThrow());
        Expression statement = null;
        boolean filtered = false;
        boolean all = false;
        Boolean capped = null;
        for (int depth = 0; depth < 24 && current instanceof MethodCallExpr call; depth++) {
            String method = call.getNameAsString();
            if (QueryOptions.limit(call) && capped == null) {
                capped = QueryOptions.bounded(call);
            }
            if (DaoApi.accepts(method) && DaoApi.of(call).orElse(null) == DaoApi.JPA) {
                return SelectionVolume.at(call.getArgument(0));
            }
            if (LOAD.contains(method) && !call.getArguments().isEmpty() && call.getScope()
                    .filter(DaoSelections::manager).isPresent()) {
                if (Boolean.TRUE.equals(capped)) {
                    return QueryWindow.RESTRICTED;
                }
                if (!method.equals("load")) {
                    statement = call.getArgument(0);
                }
                if (statement != null) {
                    QueryWindow volume = SelectionVolume.at(statement);
                    return volume == QueryWindow.ALL && filtered ? QueryWindow.MATCHING : volume;
                }
                return filtered ? QueryWindow.MATCHING : all ? QueryWindow.ALL : null;
            }
            if (method.equals("query") && !call.getArguments().isEmpty()) {
                statement = call.getArgument(0);
            }
            filtered |= method.equals("condition");
            all |= method.equals("all");
            if (call.getScope().isEmpty() || !STEPS.contains(method) && !DaoApi.option(method)
                    && !DaoApi.jpaBinding(method)) {
                break;
            }
            current = options.value(call.getScope().orElseThrow());
        }
        return null;
    }

    public static boolean manager(Expression receiver) {
        return library(receiver, "DataManager", "io.jmix.core.")
                || library(receiver, "UnconstrainedDataManager", "io.jmix.core.");
    }

    public static boolean library(Expression value, String name, String prefix) {
        return LocalTypes.typeOf(value).filter(name::equals).isPresent()
                && LibraryTypes.compatible(value, name, prefix + name);
    }
}

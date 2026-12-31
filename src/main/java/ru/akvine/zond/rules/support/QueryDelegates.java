package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;

import java.util.Optional;
import java.util.Set;

/** Ограничения на возвращаемую коллекцию переходят к вызывающему коду лишь при известном пути возврата. */
public final class QueryDelegates {
    private static final DataKey<Optional<Result>> KEY = new DataKey<>() {};
    private static final int MAX_DEPTH = 4;
    private static final int MAX_STEPS = 64;
    private static final Set<String> STAGES = Set.of("stream", "parallelStream", "parallel", "sequential", "toList",
            "map", "filter", "distinct", "sorted", "skip", "limit", "unordered", "getContent");
    private int remaining = MAX_STEPS;

    public record Result(QueryWindow window, MethodCallExpr terminal, boolean zeroJdbcLimit) {
        public Result(QueryWindow window, MethodCallExpr terminal) {
            this(window, terminal, false);
        }
    }

    public static Result of(MethodDeclaration method) {
        synchronized (method) {
            if (method.containsData(KEY)) {
                return method.getData(KEY).orElse(null);
            }
        }
        Result result = new QueryDelegates().summary(method, MAX_DEPTH);
        synchronized (method) {
            method.setData(KEY, Optional.ofNullable(result));
        }
        return result;
    }

    public Result summary(MethodDeclaration method, int depth) {
        if (depth <= 0 || method.getBody().isEmpty() || --remaining < 0) {
            return null;
        }
        DaoSelections analyzer = new DaoSelections(method);
        LocalDefinitions values = new LocalDefinitions(method);
        Result combined = null;
        for (ReturnStmt exit : method.getBody().orElseThrow().findAll(ReturnStmt.class)) {
            if (SharedState.execution(exit) != method || ConstantValues.isUnreachable(exit, null)) {
                continue;
            }
            Expression value = exit.getExpression().map(values::source).orElse(null);
            if (!(value instanceof MethodCallExpr call)) {
                return null;
            }
            if (Evidence.named(call, "emptyList", "emptySet") && LibrarySymbols.on(call, "java.util.Collections")
                    || call.getNameAsString().equals("of") && call.getArguments().isEmpty()
                    && (LibrarySymbols.on(call, "java.util.List") || LibrarySymbols.on(call, "java.util.Set"))) {
                continue;
            }
            Result result = returned(call, depth, analyzer, values);
            if (result == null) {
                return null;
            }
            if (combined == null) {
                combined = result;
            } else if (combined.window() != QueryWindow.RESTRICTED || result.window() != QueryWindow.RESTRICTED) {
                // Каждый путь должен вести к одной и той же выборке, иначе неизвестно, какую схему применять.
                if (combined.terminal() != result.terminal()) {
                    return null;
                }
            }
        }
        return combined;
    }

    public Result returned(MethodCallExpr start, int depth, DaoSelections analyzer, LocalDefinitions values) {
        MethodCallExpr call = start;
        boolean capped = false;
        boolean mapped = false;
        while (--remaining >= 0) {
            QueryRead direct = analyzer.analyze(call);
            if (direct != null) {
                if (capped || direct.window() == QueryWindow.RESTRICTED) {
                    return new Result(QueryWindow.RESTRICTED, call);
                }
                return mapped ? null : new Result(direct.window(), call, direct.zeroJdbcLimit());
            }
            String name = call.getNameAsString();
            if (STAGES.contains(name)) {
                capped |= name.equals("limit") && call.getArguments().size() == 1
                        && IterationBounds.nonNegative(call.getArgument(0)) != Long.MAX_VALUE;
                mapped |= name.equals("filter") || name.equals("distinct")
                        || name.equals("map") && !QueryProjection.mapsRow(call);
                if (!(call.getScope().map(values::source).orElse(null) instanceof MethodCallExpr parent)) {
                    return null;
                }
                call = parent;
                continue;
            }
            TypeDeclaration<?> owner = enclosing(call);
            if (owner == null || depth == 1 || mapped) {
                return null;
            }
            MethodDeclaration next = QueryTargets.method(call, owner);
            if (next == null || !QueryRead.returnsRows(next)) {
                return null;
            }
            Result result = summary(next, depth - 1);
            return result == null || !capped ? result : new Result(QueryWindow.RESTRICTED, result.terminal());
        }
        return null;
    }

    public static TypeDeclaration<?> enclosing(MethodCallExpr call) {
        if (call.getScope().isPresent() && !call.getScope().orElseThrow().isThisExpr()) {
            return QueryRead.owner(call.getScope().orElseThrow());
        }
        Node scope = Nodes.enclosingCallable(call).flatMap(Node::getParentNode).orElse(null);
        return scope instanceof TypeDeclaration<?> type ? type : null;
    }
}

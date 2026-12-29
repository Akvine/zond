package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

import java.util.List;
import java.util.Set;

import static ru.akvine.zond.rules.flow.FlowObservations.IS_EMPTY_CALL;

/** Контракты библиотечных коллекций и представлений без преобразования элементов. */
public final class CollectionContracts {
    private static final String COLLECTORS = "java.util.stream.Collectors";
    private static final String STREAM = "java.util.stream.Stream";
    private static final Set<String> STREAM_TYPES = Set.of(STREAM);
    private static final Set<String> PIPELINE = Set.of("filter", "map", "flatMap", "mapMulti", "sorted", "peek",
            "takeWhile", "dropWhile", "limit", "skip", "distinct", "sequential", "parallel", "unordered", "onClose");

    private CollectionContracts() {
    }

    public static boolean nonEmpty(Expression iterable, FlowState state) {
        if (!state.hasFacts()) {
            return false;
        }
        Expression source = Nodes.unwrap(iterable);
        if (source instanceof MethodCallExpr call && LinearSources.mapView(call)) {
            source = call.getScope().orElseThrow();
        } else if (!(source instanceof NameExpr) || !LinearSources.isCollection(source)) {
            return false;
        }
        if (!(source instanceof NameExpr name)) {
            return false;
        }
        FlowValue empty = state.fact(name.getNameAsString() + IS_EMPTY_CALL);
        return empty != null && empty.isConstant(0);
    }

    public static boolean returnsCollection(MethodDeclaration method) {
        if (!method.isPrivate() || method.getBody().isEmpty()) {
            return false;
        }
        List<ReturnStmt> returns = method.getBody().get().findAll(ReturnStmt.class,
                statement -> !Nodes.isInNestedScope(statement, method));
        return !returns.isEmpty() && returns.stream().allMatch(result ->
                result.getExpression().filter(CollectionContracts::collects).isPresent());
    }

    public static boolean collects(Expression value) {
        if (!(Nodes.unwrap(value) instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
            return false;
        }
        boolean container = switch (call.getNameAsString()) {
            case "toList" -> call.getArguments().isEmpty();
            case "toArray" -> call.getArguments().isEmpty()
                    || call.getArguments().size() == 1 && creates(call.getArgument(0));
            case "collect" -> call.getArguments().size() == 1 && collector(call.getArgument(0), 0);
            default -> false;
        };
        return container && !Types.isDeclaredInProject(call) && stream(call.getScope().orElseThrow());
    }

    public static boolean collector(Expression value, int depth) {
        if (depth > 8 || !(Nodes.unwrap(value) instanceof MethodCallExpr call)
                || !LibrarySymbols.qualified(call, COLLECTORS)) {
            return false;
        }
        int count = call.getArguments().size();
        return switch (call.getNameAsString()) {
            case "toList", "toSet", "toUnmodifiableList", "toUnmodifiableSet" -> count == 0;
            case "toMap", "toConcurrentMap", "toUnmodifiableMap" -> count == 2 || count == 3
                    || count == 4 && creates(call.getArgument(3));
            case "groupingBy", "groupingByConcurrent" -> count == 1 || count == 2
                    || count == 3 && creates(call.getArgument(1));
            case "partitioningBy" -> count == 1 || count == 2;
            case "toCollection" -> count == 1 && creates(call.getArgument(0));
            case "mapping", "filtering", "flatMapping" -> count == 2 && collector(call.getArgument(1), depth + 1);
            default -> false;
        };
    }

    public static boolean creates(Expression supplier) {
        Expression value = Nodes.unwrap(supplier);
        if (value instanceof MethodReferenceExpr reference) {
            return reference.getIdentifier().equals("new");
        }
        return value.isLambdaExpr() && value.asLambdaExpr().getExpressionBody().map(Nodes::unwrap)
                .filter(body -> body.isObjectCreationExpr() || body.isArrayCreationExpr()).isPresent();
    }

    public static boolean stream(Expression source) {
        Expression current = Nodes.unwrap(source);
        for (int depth = 0; depth < 24; depth++) {
            if (!(current instanceof MethodCallExpr call)) {
                break;
            }
            if (Types.isDeclaredInProject(call)) {
                break;
            }
            String name = call.getNameAsString();
            if ((name.equals("stream") || name.equals("parallelStream")) && call.getArguments().isEmpty()
                    && call.getScope().filter(LinearSources::isCollection).isPresent()) {
                return true;
            }
            if (name.equals("stream") && LibrarySymbols.qualified(call, "java.util.Arrays")
                    || (name.equals("of") || name.equals("ofNullable") || name.equals("empty"))
                    && LibrarySymbols.qualified(call, STREAM)) {
                return true;
            }
            if (!PIPELINE.contains(name) || call.getScope().isEmpty()) {
                break;
            }
            current = Nodes.unwrap(call.getScope().orElseThrow());
        }
        return Types.isKindOf(current, STREAM_TYPES).orElse(false) || LibraryTypes.isType(current, STREAM);
    }
}

package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;

import java.util.Set;

/** Для замены запроса на count или exists должны быть известны все читатели загруженной коллекции. */
public record QueryUse(Kind kind, MethodCallExpr site, boolean sorted, MethodCallExpr buffer) {
    private static final QueryUse UNKNOWN = new QueryUse(Kind.OTHER, null, false, null);
    private static final int MAX_STEPS = 32;
    private static final Set<String> STAGES = Set.of("parallel", "sequential", "unordered", "map", "mapToInt",
            "mapToDouble", "mapToLong", "mapToObj", "asLongStream", "asDoubleStream", "boxed", "sorted");
    private static final Set<String> SELECT = Set.of("filter", "anyMatch", "noneMatch", "allMatch");
    private static final Set<String> FIRST = Set.of("findFirst", "findAny");
    private static final Set<String> AGGREGATES = Set.of("min", "max", "average", "sum", "summaryStatistics");
    private static final Set<String> COLLECTORS = Set.of("toList", "toSet", "toCollection",
            "toUnmodifiableList", "toUnmodifiableSet");
    private static final Set<String> REDUCTIONS = Set.of("summingInt", "summingLong", "summingDouble",
            "averagingInt", "averagingLong", "averagingDouble", "summarizingInt", "summarizingLong",
            "summarizingDouble", "minBy", "maxBy");

    public enum Kind {
        OTHER, COUNT, EXISTS, CUT, FILTER, AGGREGATE
    }

    public static QueryUse from(QueryRead read) {
        if (read.source() != QueryRead.Source.DATABASE && read.source() != QueryRead.Source.DIRECT) {
            return UNKNOWN;
        }
        return collection(read.query(), MAX_STEPS);
    }

    public static QueryUse collection(Expression value, int budget) {
        if (budget <= 0) {
            return UNKNOWN;
        }
        Node parent = value.getParentNode().orElse(null);
        if (parent instanceof EnclosedExpr outer) {
            return collection(outer, budget - 1);
        }
        if (parent instanceof VariableDeclarator local
                && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr) {
            return localUses(local, local, budget - 1);
        }
        if (parent instanceof AssignExpr assignment && assignment.getValue() == value
                && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                && assignment.getParentNode().orElse(null) instanceof ExpressionStmt
                && LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) instanceof VariableDeclarator local
                && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr) {
            return localUses(local, assignment, budget - 1);
        }
        if (parent instanceof ObjectCreationExpr copy && copy.getArguments().size() == 1
                && copy.getAnonymousClassBody().isEmpty() && (LibraryTypes.compatible(copy.getType(), "java.util.ArrayList")
                || LibraryTypes.compatible(copy.getType(), "java.util.LinkedList"))) {
            return collection(copy, budget - 1);
        }
        if (!(parent instanceof MethodCallExpr call) || ConstantValues.isUnreachable(call, null)) {
            return UNKNOWN;
        }
        if (call.getScope().orElse(null) != value) {
            if (call.getArguments().size() == 1 && (Evidence.named(call, "unmodifiableList", "unmodifiableCollection",
                    "synchronizedList") && LibrarySymbols.on(call, "java.util.Collections")
                    || call.getNameAsString().equals("copyOf") && LibrarySymbols.on(call, "java.util.List"))) {
                return collection(call, budget - 1);
            }
            return collectionArgument(call, value);
        }
        String method = call.getNameAsString();
        int arity = call.getArguments().size();
        if (arity == 0) {
            if (method.equals("size") || method.equals("getNumberOfElements")) {
                return basic(Kind.COUNT, call);
            }
            if (method.equals("isEmpty") || method.equals("hasContent")) {
                return basic(Kind.EXISTS, call);
            }
            if (method.equals("stream") || method.equals("parallelStream")) {
                return stream(call);
            }
            if (method.equals("getContent")) {
                return collection(call, budget - 1);
            }
            if (method.equals("getFirst") || method.equals("getLast")) {
                return basic(Kind.CUT, call);
            }
            if (method.equals("iterator")) {
                MethodCallExpr next = StreamDemand.nextCall(call);
                if (next != null && Evidence.named(next, "hasNext", "next")) {
                    return basic(next.getNameAsString().equals("hasNext") ? Kind.EXISTS : Kind.CUT, next);
                }
            }
        }
        if (method.equals("contains") && arity == 1) {
            return basic(Kind.FILTER, call);
        }
        if (method.equals("get") && arity == 1 && IterationBounds.nonNegative(call.getArgument(0)) == 0
                || method.equals("subList") && arity == 2 && !entireList(value, call)) {
            return basic(Kind.CUT, call);
        }
        return UNKNOWN;
    }

    public static boolean entireList(Expression value, MethodCallExpr call) {
        Expression end = Nodes.unwrap(call.getArgument(1));
        return IterationBounds.nonNegative(call.getArgument(0)) == 0 && end instanceof MethodCallExpr size
                && size.getNameAsString().equals("size") && size.getArguments().isEmpty()
                && size.getScope().filter(scope -> SharedState.sameObject(scope, value)).isPresent();
    }

    public static QueryUse localUses(VariableDeclarator local, Node definition, int budget) {
        Node scope = Nodes.localBindingScope(local).orElse(null);
        if (scope == null || budget <= 0) {
            return UNKNOWN;
        }
        String name = local.getNameAsString();
        LocalDefinitions definitions = definition != local || ConstantValues.isReassigned(local)
                ? new LocalDefinitions(local) : null;
        QueryUse result = null;
        for (NameExpr use : scope.findAll(NameExpr.class, candidate -> candidate.getNameAsString().equals(name))) {
            if (LocalTypes.findDeclaration(use).orElse(null) != local || ConstantValues.isUnreachable(use, null)) {
                continue;
            }
            if (SharedState.execution(use) != SharedState.execution(local) || --budget <= 0) {
                return UNKNOWN;
            }
            if (definitions != null) {
                if (use.getParentNode().orElse(null) instanceof AssignExpr assignment
                        && assignment.getTarget() == use && assignment.getOperator() == AssignExpr.Operator.ASSIGN) {
                    continue;
                }
                Set<Node> writes = definitions.reaching(use);
                if (writes.isEmpty()) {
                    return UNKNOWN;
                }
                if (writes.stream().noneMatch(write -> write == definition)) {
                    continue;
                }
            }
            QueryUse path = collection(use, budget);
            if (path == UNKNOWN || result != null && !(path.scalar() && result.scalar())) {
                return UNKNOWN;
            }
            if (result == null || path.kind() == Kind.COUNT) {
                result = path;
            }
        }
        return result == null ? UNKNOWN : result;
    }

    public boolean scalar() {
        return kind == Kind.COUNT || kind == Kind.EXISTS;
    }

    public static QueryUse collectionArgument(MethodCallExpr call, Expression value) {
        if (call.getArguments().isEmpty() || call.getArgument(0) != value) {
            return UNKNOWN;
        }
        if (Evidence.named(call, "min", "max") && LibrarySymbols.on(call, "java.util.Collections")) {
            return basic(Kind.AGGREGATE, call);
        }
        if (Evidence.named(call, "isEmpty", "isNotEmpty")
                && (LibrarySymbols.on(call, "org.springframework.util.CollectionUtils")
                || LibrarySymbols.on(call, "org.apache.commons.collections4.CollectionUtils"))) {
            return basic(Kind.EXISTS, call);
        }
        return UNKNOWN;
    }

    public static QueryUse stream(MethodCallExpr start) {
        MethodCallExpr current = start;
        boolean sorted = false;
        boolean projected = false;
        boolean transferable = true;
        for (int step = 0; step < MAX_STEPS; step++) {
            MethodCallExpr next = StreamDemand.nextCall(current);
            if (next == null || ConstantValues.isUnreachable(next, null)) {
                break;
            }
            String name = next.getNameAsString();
            if (STAGES.contains(name)) {
                sorted |= name.equals("sorted");
                projected |= name.startsWith("map");
                transferable &= QueryProjection.mapsRow(next);
                current = next;
                continue;
            }
            if (name.equals("skip") && next.getArguments().size() == 1
                    && IterationBounds.nonNegative(next.getArgument(0)) == 0) {
                current = next;
                continue;
            }
            if (transferable && (projected || !QueryProjection.nullCheck(next))
                    && SELECT.contains(name) && (!name.equals("filter")
                    || !constantPredicate(next) && !LazyPipeline.unconsumed(next, true, MAX_STEPS))) {
                return new QueryUse(Kind.FILTER, next, sorted, materialization(next));
            }
            if ((!sorted || transferable) && (FIRST.contains(name)
                    || isCut(next) && !LazyPipeline.unconsumed(next, true, MAX_STEPS))) {
                return new QueryUse(Kind.CUT, next, sorted, null);
            }
            if (name.equals("count") || collector(next).equals("counting")) {
                return new QueryUse(Kind.COUNT, next, sorted, null);
            }
            if (transferable && (AGGREGATES.contains(name) || REDUCTIONS.contains(collector(next)))) {
                return new QueryUse(Kind.AGGREGATE, next, sorted, null);
            }
            return new QueryUse(Kind.OTHER, next, sorted, materialization(next));
        }
        return UNKNOWN;
    }

    public static boolean isCut(MethodCallExpr next) {
        if (next.getArguments().size() != 1 || !Evidence.named(next, "skip", "limit")) {
            return false;
        }
        long count = IterationBounds.nonNegative(next.getArgument(0));
        return next.getNameAsString().equals("skip") ? count != 0 : count != Long.MAX_VALUE;
    }

    public static boolean constantPredicate(MethodCallExpr predicate) {
        return predicate.getArguments().size() == 1 && predicate.getArgument(0).toLambdaExpr()
                .flatMap(lambda -> lambda.getExpressionBody()).flatMap(ConstantValues::condition).isPresent();
    }

    public static MethodCallExpr materialization(MethodCallExpr start) {
        MethodCallExpr call = start;
        for (int step = 0; step < MAX_STEPS && call != null; step++) {
            if (Evidence.named(call, "toList", "toArray") || COLLECTORS.contains(collector(call))) {
                return call;
            }
            if (StreamChains.isLimiting(call) || !STAGES.contains(call.getNameAsString())
                    && !Evidence.named(call, "filter", "distinct", "peek", "flatMap", "mapMulti")) {
                break;
            }
            call = StreamDemand.nextCall(call);
        }
        return null;
    }

    public static String collector(MethodCallExpr call) {
        if (call.getNameAsString().equals("collect") && call.getArguments().size() == 1
                && Nodes.unwrap(call.getArgument(0)) instanceof MethodCallExpr factory
                && LibrarySymbols.on(factory, "java.util.stream.Collectors")) {
            return factory.getNameAsString();
        }
        return "";
    }

    public static QueryUse basic(Kind kind, MethodCallExpr site) {
        return new QueryUse(kind, site, false, null);
    }
}

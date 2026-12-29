package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.SourceIndexes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Режим потока определяет последняя настройка перед терминальной операцией, в том числе для ранних стадий. */
public final class ParallelPipelines {
    private static final SourceIndexes.Key<ParallelPipelines> KEY = new SourceIndexes.Key<>();
    private static final ParallelPipelines EMPTY = new ParallelPipelines(List.of(), Map.of(), Set.of());
    private static final int MAX_STEPS = 64;
    private static final Set<String> STAGES = Set.of(
            "map", "mapToObj", "mapToInt", "mapToDouble", "mapToLong", "flatMap", "flatMapToInt",
            "flatMapToDouble", "flatMapToLong", "mapMulti", "mapMultiToInt", "mapMultiToLong",
            "mapMultiToDouble", "filter", "peek", "takeWhile", "dropWhile", "sorted", "limit",
            "skip", "distinct", "asDoubleStream", "asLongStream", "boxed", "unordered", "parallel",
            "sequential", "onClose");
    private static final Set<String> TERMINALS = Set.of(
            "forEach", "forEachOrdered", "collect", "toList", "toArray", "reduce", "min", "max",
            "count", "sum", "average", "summaryStatistics", "findAny", "findFirst", "anyMatch",
            "allMatch", "noneMatch");
    private static final Set<String> SUPPORT = Set.of("stream", "intStream", "longStream", "doubleStream");
    private static final Set<String> EXPANDING = Set.of(
            "flatMap", "flatMapToInt", "flatMapToDouble", "flatMapToLong", "mapMulti",
            "mapMultiToDouble", "mapMultiToInt", "mapMultiToLong");
    private final List<Pipeline> pipelines;
    private final Map<Node, Callback> callbacks;
    private final Set<Node> empty;

    private ParallelPipelines(List<Pipeline> pipelines, Map<Node, Callback> callbacks, Set<Node> empty) {
        this.pipelines = pipelines;
        this.callbacks = callbacks;
        this.empty = empty;
    }

    public record Callback(MethodCallExpr operation, Expression argument, Expression action, boolean concurrent) {
    }

    public record Pipeline(MethodCallExpr mode, MethodCallExpr terminal, List<Callback> callbacks) {
        public Pipeline {
            callbacks = List.copyOf(callbacks);
        }
    }

    public static ParallelPipelines of(SourceFile source) {
        return source.indexed(KEY, ParallelPipelines::build);
    }

    public static ParallelPipelines empty() {
        return EMPTY;
    }

    public List<Pipeline> pipelines() {
        return pipelines;
    }

    public Optional<Callback> enclosing(Node site) {
        if (!callbacks.isEmpty()) {
            for (Node node = site; node != null && !(node instanceof BodyDeclaration<?>);
                    node = node.getParentNode().orElse(null)) {
                Callback callback = callbacks.get(node);
                if (callback != null) {
                    return Optional.of(callback);
                }
            }
        }
        return Optional.empty();
    }

    public boolean skipped(Node site) {
        if (!empty.isEmpty()) {
            for (Node node = site; node != null && !(node instanceof BodyDeclaration<?>);
                    node = node.getParentNode().orElse(null)) {
                if (empty.contains(node)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static ParallelPipelines build(SourceFile source) {
        List<MethodCallExpr> calls = source.nodesOf(MethodCallExpr.class);
        if (calls.stream().noneMatch(ParallelPipelines::startsParallel)) {
            return EMPTY;
        }
        Map<Node, List<MethodCallExpr>> switches = new IdentityHashMap<>();
        for (MethodCallExpr call : calls) {
            if (toggle(call) && call.getParentNode().orElse(null) instanceof ExpressionStmt) {
                call.getScope().flatMap(LocalTypes::findDeclaration).ifPresent(target ->
                        switches.computeIfAbsent(target, ignored -> new ArrayList<>()).add(call));
            }
        }
        List<Pipeline> pipelines = new ArrayList<>();
        Map<Node, Callback> callbacks = new IdentityHashMap<>();
        Set<Node> empty = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MethodCallExpr call : calls) {
            if (!TERMINALS.contains(call.getNameAsString()) || call.getScope().isEmpty()) {
                continue;
            }
            Pipeline pipeline = trace(call, switches, empty);
            if (pipeline == null || pipeline.callbacks().isEmpty()) {
                continue;
            }
            pipelines.add(pipeline);
            for (Callback callback : pipeline.callbacks()) {
                callbacks.put(callback.argument(), callback);
                callbacks.put(callback.action(), callback);
            }
        }
        return new ParallelPipelines(List.copyOf(pipelines), callbacks, empty);
    }

    public static boolean startsParallel(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (call.getArguments().isEmpty()) {
            return name.equals("parallelStream") || name.equals("parallel");
        }
        int count = call.getArguments().size();
        return SUPPORT.contains(name) && (count == 2 || count == 3)
                && LibrarySymbols.on(call, "java.util.stream.StreamSupport")
                && ConstantValues.evaluate(call.getArgument(count - 1)).filter(Boolean.TRUE::equals).isPresent();
    }

    public static boolean toggle(MethodCallExpr call) {
        return call.getArguments().isEmpty()
                && (call.getNameAsString().equals("sequential") || call.getNameAsString().equals("parallel"));
    }

    public static Pipeline trace(MethodCallExpr terminal, Map<Node, List<MethodCallExpr>> switches, Set<Node> empty) {
        List<MethodCallExpr> reversed = new ArrayList<>();
        reversed.add(terminal);
        Expression receiver = terminal.getScope().orElseThrow();
        MethodCallExpr mode = null;
        for (int step = 0; step < MAX_STEPS; step++) {
            receiver = Nodes.unwrap(receiver);
            if (receiver instanceof MethodCallExpr call) {
                if (toggle(call) || startsParallel(call)) {
                    mode = latest(mode, call);
                }
                if (!STAGES.contains(call.getNameAsString()) || call.getScope().isEmpty()) {
                    break;
                }
                reversed.add(call);
                receiver = call.getScope().get();
                continue;
            }
            if (!receiver.isNameExpr()) {
                break;
            }
            Node declared = LocalTypes.findDeclaration(receiver).orElse(null);
            if (declared == null) {
                break;
            }
            for (MethodCallExpr change : switches.getOrDefault(declared, List.of())) {
                if (change.getEnd().isPresent() && terminal.getBegin().isPresent()
                        && change.getEnd().get().isBefore(terminal.getBegin().get())
                        && !Branches.areExclusive(change, terminal)
                        && (!Branches.isConditionalBefore(change, terminal) || startsParallel(change))) {
                    mode = latest(mode, change);
                }
            }
            if (!(declared instanceof VariableDeclarator local) || local.getInitializer().isEmpty()
                    || !(local.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                    || ConstantValues.isReassigned(local)) {
                break;
            }
            receiver = local.getInitializer().get();
        }
        if (mode == null || !startsParallel(mode) || !isStreamSource(receiver)) {
            return null;
        }
        if (Nodes.enclosingCallable(terminal).filter(method -> ConstantValues.isUnreachable(terminal, method)).isPresent()) {
            return null;
        }
        return new Pipeline(mode, terminal, callbacks(receiver, reversed.reversed(), empty));
    }

    public static MethodCallExpr latest(MethodCallExpr previous, MethodCallExpr candidate) {
        if (previous == null || candidate.getName().getBegin().isPresent() && previous.getName().getBegin().isPresent()
                && previous.getName().getBegin().get().isBefore(candidate.getName().getBegin().get())) {
            return candidate;
        }
        return previous;
    }

    public static boolean isStreamSource(Expression receiver) {
        if (receiver instanceof MethodCallExpr call) {
            if (call.getNameAsString().equals("parallelStream") || call.getNameAsString().equals("stream")) {
                return Types.declaration(call).map(method -> Set.of("Stream", "IntStream", "LongStream", "DoubleStream")
                        .contains(LocalTypes.typeName(method.getType()))).orElse(true);
            }
            if (startsParallel(call)) {
                return true;
            }
        }
        return IterationBounds.isStream(receiver);
    }

    public static List<Callback> callbacks(Expression source, List<MethodCallExpr> stages, Set<Node> empty) {
        long bound = IterationBounds.upperBound(source, 12);
        List<Callback> callbacks = new ArrayList<>();
        for (MethodCallExpr stage : stages) {
            String name = stage.getNameAsString();
            if (name.equals("limit") || name.equals("skip")) {
                bound = newBound(stage, bound);
                continue;
            }
            if (!name.equals("onClose")) {
                for (Expression argument : stage.getArguments()) {
                    Expression action = LocalTypes.initialExpression(argument);
                    if (bound == 0) {
                        empty.add(argument);
                    } else if (action.isLambdaExpr() || action.isMethodReferenceExpr() || nestedFunctions(action)) {
                        boolean concurrent = bound != 1 && !name.equals("forEachOrdered");
                        callbacks.add(new Callback(stage, argument, action, concurrent));
                    }
                }
            }
            if (bound != 0 && EXPANDING.contains(name)) {
                bound = -1;
            }
        }
        return callbacks;
    }

    public static long newBound(MethodCallExpr stage, long bound) {
        if (stage.getArguments().size() != 1) {
            return bound;
        }
        long count = IterationBounds.nonNegative(stage.getArgument(0));
        if (count < 0) {
            return bound;
        }
        if (stage.getNameAsString().equals("limit")) {
            return bound < 0 ? count : Math.min(bound, count);
        }
        return bound < 0 ? bound : Math.max(0, bound - count);
    }

    public static boolean nestedFunctions(Expression argument) {
        return argument instanceof MethodCallExpr && argument.stream()
                .anyMatch(node -> node instanceof Expression expression
                        && (expression.isLambdaExpr() || expression.isMethodReferenceExpr()));
    }
}

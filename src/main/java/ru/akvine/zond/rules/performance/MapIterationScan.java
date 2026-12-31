package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.GuardedSize;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.StreamDemand;
import ru.akvine.zond.rules.support.TraversalSource;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** Общие результаты анализа jr:241 и jr:1301 в пределах одного модуля и целевой версии Java. */
public final class MapIterationScan {
    private static final PerSources<MapIterationScan> CACHE = new PerSources<>();
    private static final Set<String> IDENTITY = Set.of("distinct", "sorted", "filter", "peek", "skip", "limit",
            "takeWhile", "dropWhile", "unordered", "parallel", "sequential", "onClose");
    private static final Set<String> PER_ELEMENT = Set.of("forEach", "forEachOrdered", "filter", "peek", "map",
            "mapToInt", "mapToLong", "mapToDouble", "flatMap", "anyMatch", "noneMatch", "allMatch");

    private final List<SourceFile> sources;
    private List<Visit> visits;
    private int release;

    public MapIterationScan(List<SourceFile> sources) {
        this.sources = sources;
    }

    public record Visit(SourceFile source, Node site, IteratedMap map, boolean invalidation,
                        boolean readsValue, MapKeyProbe search) {
        public int line() {
            return site.getBegin().map(position -> position.line).orElse(0);
        }
    }

    public static List<Visit> analyze(List<SourceFile> sources, int targetJava) {
        return CACHE.get(sources, MapIterationScan::new).visits(targetJava);
    }

    public synchronized List<Visit> visits(int targetJava) {
        if (visits == null || release != targetJava) {
            visits = scan(targetJava);
            release = targetJava;
        }
        return visits;
    }

    public List<Visit> scan(int targetJava) {
        List<Visit> result = new ArrayList<>();
        MapIterationReads reads = new MapIterationReads(sources);
        for (SourceFile source : sources) {
            for (ForEachStmt loop : source.nodesOf(ForEachStmt.class)) {
                IteratedMap map = IteratedMap.of(loop.getIterable());
                if (map != null && !LazyPipeline.insideDormantCallback(loop)) {
                    boolean lookup = reads.reads(map, loop.getVariable().getVariable(0), loop.getBody());
                    report(result, new Visit(source, loop, map, lookup && MapAccessOrder.changesOrder(map),
                            lookup, MapKeyProbe.loop(map, loop)), false);
                }
            }
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                String name = call.getNameAsString();
                if (call.getScope().isEmpty()) {
                    continue;
                }
                Expression receiver = call.getScope().orElseThrow();
                if (name.equals("forEach") && call.getArguments().size() == 1) {
                    Expression action = LocalTypes.initialExpression(call.getArgument(0));
                    boolean pair = action instanceof LambdaExpr lambda && lambda.getParameters().size() == 2;
                    IteratedMap map = pair ? IteratedMap.create(call, false) : IteratedMap.of(receiver);
                    if (map != null && !LazyPipeline.insideDormantCallback(call)) {
                        boolean lookup = matches(map, action, reads);
                        report(result, new Visit(source, call.getName(), map, lookup && MapAccessOrder.changesOrder(map),
                                lookup, MapKeyProbe.each(map, call, action)), false);
                    }
                } else if ((name.equals("stream") || name.equals("parallelStream")) && call.getArguments().isEmpty()) {
                    IteratedMap map = IteratedMap.of(receiver);
                    if (map != null && !LazyPipeline.unconsumed(call, true, 32) && !LazyPipeline.insideDormantCallback(call)) {
                        stream(result, source, call, map, reads, targetJava);
                    }
                }
            }
        }
        result.sort(Comparator.comparing((Visit visit) -> visit.source().path()).thenComparingInt(Visit::line));
        return List.copyOf(result);
    }

    public static void report(List<Visit> result, Visit visit, boolean shortStream) {
        if (!visit.readsValue() && visit.search() == null || ConstantValues.isUnreachable(visit.site(), null)) {
            return;
        }
        IteratedMap map = visit.map();
        if (visit.invalidation() || !shortStream && !IterationBounds.isSmallSource(map.owner())
                && !GuardedSize.smallSource(map.owner(), visit.site())) {
            result.add(visit);
        }
    }

    public static void stream(List<Visit> result, SourceFile file, MethodCallExpr head, IteratedMap input,
                              MapIterationReads reads, int targetJava) {
        IteratedMap map = input;
        boolean live = true;
        MapKeyProbe search = MapKeyProbe.stream(map, head);
        MethodCallExpr call = StreamDemand.nextCall(head);
        if (search != null && StreamDemand.at(call, targetJava).reason() == StreamDemand.Reason.ZERO_LIMIT) {
            return;
        }
        for (int step = 0; call != null && step < 32; step++) {
            String name = call.getNameAsString();
            if (PER_ELEMENT.contains(name) && call.getArguments().size() == 1) {
                Expression function = LocalTypes.initialExpression(call.getArgument(0));
                if (matches(map, function, reads)) {
                    Expression receiver = call.getScope().orElseThrow();
                    if (!IterationBounds.atMostOne(receiver) && StreamDemand.at(call, targetJava).reason()
                            == StreamDemand.Reason.UNKNOWN) {
                        report(result, new Visit(file, head.getName(), input, live && MapAccessOrder.changesOrder(input),
                                true, search), search == null && IterationBounds.isSmallSource(receiver));
                        return;
                    }
                    // findFirst может получить значение один раз, но до совпадения filter перебирает все ключи.
                    break;
                }
                if (name.equals("map") && projectsKey(map, function)) {
                    map = map.keys();
                    call = StreamDemand.nextCall(call);
                    continue;
                }
            }
            if (!IDENTITY.contains(name) || !TraversalSource.stage(name)) {
                break;
            }
            // sorted сначала читает все ключи. К моменту вызова get итератор уже исчерпан.
            live &= !name.equals("sorted");
            call = StreamDemand.nextCall(call);
        }
        if (search != null) {
            report(result, new Visit(file, head.getName(), input, false, false, search), false);
        }
    }

    public static boolean matches(IteratedMap map, Expression function, MapIterationReads reads) {
        if (function instanceof MethodReferenceExpr reference) {
            return !map.entries() && reference.getIdentifier().equals("get") && map.boundTo(reference);
        }
        return function instanceof LambdaExpr lambda && !lambda.getParameters().isEmpty()
                && reads.reads(map, lambda.getParameter(0), lambda.getBody());
    }

    public static boolean projectsKey(IteratedMap map, Expression function) {
        if (function instanceof LambdaExpr lambda && lambda.getParameters().size() == 1) {
            return lambda.getExpressionBody().filter(value -> map.key(lambda.getParameter(0), value)).isPresent();
        }
        return map.entries() && GroupedLists.keyOnly(function) || !map.entries()
                && function instanceof MethodCallExpr identity && identity.getNameAsString().equals("identity")
                && identity.getArguments().isEmpty() && LibrarySymbols.on(identity, "java.util.function.Function");
    }
}

package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.performance.SortedPrefix;
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.DataTraversal;
import ru.akvine.zond.rules.support.GuardedSize;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.StreamDemand;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Для одной сортировки выдаётся одна рекомендация. Сначала проверяется, можно ли обойтись без сортировки. */
public record StreamSortAnalysis(int targetJava, List<Finding> findings) {
    private static final PerSources<StreamSortAnalysis> CACHE = new PerSources<>();
    private static final Set<String> TRANSPARENT = Set.of("parallel", "sequential", "onClose");
    private static final Set<String> TRANSFORMS = Set.of("map", "mapToObj", "mapToInt", "mapToLong", "mapToDouble",
            "flatMap", "flatMapToInt", "flatMapToLong", "flatMapToDouble");
    private static final Set<String> CONVERSIONS = Set.of("boxed", "asLongStream", "asDoubleStream");

    public enum Kind {
        FIRST, FILTER, UNORDERED
    }

    public record Finding(SourceFile file, Node position, Kind kind, String message) {
    }

    public static StreamSortAnalysis of(List<SourceFile> sources, int targetJava) {
        StreamSortAnalysis known = CACHE.get(sources, files -> analyze(files, targetJava));
        return known.targetJava() == targetJava ? known : analyze(sources, targetJava);
    }

    public static StreamSortAnalysis analyze(List<SourceFile> sources, int targetJava) {
        OrderCallbacks callbacks = new OrderCallbacks(sources);
        StreamAggregate aggregate = new StreamAggregate(callbacks);
        List<Finding> findings = new ArrayList<>();
        for (SourceFile source : sources) {
            for (MethodCallExpr sorted : source.nodesOf(MethodCallExpr.class)) {
                if (!sorted.getNameAsString().equals("sorted") || sorted.getArguments().size() > 1
                        || !StreamReceivers.jdk(sorted, sources) || !ActiveInvocations.active(sorted)
                        || !DataTraversal.sortRuns(sorted, targetJava)) {
                    continue;
                }
                Expression input = sorted.getScope().orElseThrow();
                if (StreamCardinality.atMostOne(input) || GuardedSize.smallSource(input, sorted)
                        || sorted.getArguments().isEmpty() && SortedPrefix.knownOrdering(input, sorted)
                        || !sorted.getArguments().isEmpty() && !callbacks.safe(sorted.getArgument(0))) {
                    continue;
                }
                Finding finding = inspect(source, sorted, callbacks, aggregate);
                if (finding != null) {
                    findings.add(finding);
                }
            }
        }
        return new StreamSortAnalysis(targetJava, List.copyOf(findings));
    }

    public static Finding inspect(SourceFile source, MethodCallExpr sorted, OrderCallbacks callbacks,
                                   StreamAggregate aggregate) {
        boolean adjacent = true;
        boolean original = true;
        MethodCallExpr filter = null;
        MethodCallExpr current = sorted;
        for (int step = 0; step < 32; step++) {
            current = StreamDemand.nextCall(current);
            if (current == null) {
                break;
            }
            String name = current.getNameAsString();
            if (TRANSPARENT.contains(name)) {
                continue;
            }
            if (adjacent && name.equals("findFirst") && current.getArguments().isEmpty()) {
                return new Finding(source, sorted.getName(), Kind.FIRST,
                        "Ради первого элемента sorted() может отсортировать весь поток за O(N log N). "
                                + "Для поиска за O(N) используйте min с тем же компаратором "
                                + "или max при обратном порядке.");
            }
            if (name.equals("filter") || TRANSFORMS.contains(name)) {
                if (current.getArguments().size() != 1 || !callbacks.safe(current.getArgument(0))) {
                    break;
                }
                if (adjacent && name.equals("filter") && !OrderCallbacks.acceptsAll(current.getArgument(0))) {
                    filter = current;
                }
                original &= name.equals("filter");
            } else if (CONVERSIONS.contains(name)) {
                original = false;
            } else if (!name.equals("unordered") && !name.equals("distinct")) {
                if (aggregate.ignoresOrder(sorted, current, original)) {
                    return new Finding(source, sorted.getName(), Kind.UNORDERED,
                            "Для " + name + "(...) можно избежать сортировки всего потока за O(N log N). "
                                    + "Перед удалением sorted() проверьте побочные эффекты и выбор экземпляра "
                                    + "среди равных элементов.");
                }
                break;
            }
            adjacent = false;
        }
        return filter == null ? null : new Finding(source, filter.getName(), Kind.FILTER,
                "Сначала sorted() сортирует все элементы, затем filter() отбрасывает часть из них. "
                        + "Если предикат независим от порядка, перенесите его перед sorted().");
    }
}

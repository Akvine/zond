package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.AggregateRecomputedInLoopRule;
import ru.akvine.zond.rules.performance.LinearSearchInsteadOfMapRule;
import ru.akvine.zond.rules.performance.StreamInLoopRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class StreamTraversalPrecisionTest {
    private final StreamInLoopRule stream = new StreamInLoopRule();
    private final AggregateRecomputedInLoopRule aggregate = new AggregateRecomputedInLoopRule();
    private final LinearSearchInsteadOfMapRule lookup = new LinearSearchInsteadOfMapRule();

    @Test
    public void repeatedWorkMatchesMeasuredVisitsEvenWhenTheStreamIsSaved() {
        String code = """
                import java.util.*;
                import java.util.stream.*;
                class Batch {
                    public static void run(List<Integer> rows, List<Integer> data) {
                        for (Integer row : rows) {
                            Stream<Integer> saved = data.stream().map(Batch::observe);
                            consume(saved.count());
                            consume(data.stream().map(Batch::observe).findFirst());
                            consume(data.stream().limit(2).filter(i -> observe(i) < 0).count());
                            consume(data.stream().filter(i -> observe(i) < 0).limit(2).count());
                            consume(data.stream().map(Batch::observe).sorted().count());
                            consume(data.stream().filter(i -> observe(i) < 0).limit(0).toList());
                            Stream<Integer> full = data.stream();
                            consume(full.map(Batch::observe).toList());
                        }
                    }
                }
                """;
        List<Integer> data = IntStream.range(0, 40).boxed().toList();
        AtomicInteger visits = new AtomicInteger();
        for (Integer row : data) {
            data.stream().map(i -> visits.incrementAndGet()).count();
            data.stream().map(i -> visits.incrementAndGet()).findFirst();
            data.stream().limit(2).filter(i -> visits.incrementAndGet() < 0).count();
            data.stream().filter(i -> visits.incrementAndGet() < 0).limit(2).count();
            data.stream().map(i -> visits.incrementAndGet()).sorted().count();
            data.stream().filter(i -> visits.incrementAndGet() < 0).limit(0).toList();
            data.stream().map(i -> visits.incrementAndGet()).toList();
        }
        assertThat(visits).hasValue(data.size() * (3 + 2 * data.size()));
        assertThat(RuleTests.lines(stream, code)).containsExactly(10, 13);
        stream.setTargetJava(8);
        assertThat(RuleTests.lines(stream, code)).containsExactly(6, 10, 11, 13);
    }

    @Test
    public void returnedStreamUsesTheTerminalAtTheEndOfTheActualCallPath() {
        String helper = """
                import java.util.*;
                import java.util.stream.*;
                public class Events {
                    public static Stream<String> all(Collection<String> items) {
                        return items.stream().map(String::strip);
                    }
                    public static Stream<String> wrap(Collection<String> items) {
                        return all(items);
                    }
                }
                """;
        String caller = """
                import java.util.*;
                import java.util.stream.*;
                public class Report {
                    public void print(List<String> labels, List<String> data) {
                        for (String label : labels) {
                            Events.all(data);
                            Events.all(data).findFirst();
                            Stream<String> saved = Events.wrap(data);
                            saved.count();
                            %s
                        }
                    }
                }
                """;
        Map<String, String> fast = Map.of("Events.java", helper, "Report.java", caller.formatted(""));
        assertThat(RuleTests.checkProject(stream, fast)).isEmpty();
        Map<String, String> full = Map.of("Events.java", helper, "Report.java",
                caller.formatted("Events.wrap(data).filter(label::equals).count();"));
        stream.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.checkProject(stream, full)).singleElement().satisfies(finding -> {
            assertThat(finding.line()).isEqualTo(5);
            assertThat(finding.steps()).extracting(step -> step.file().getFileName())
                    .containsExactly(Path.of("Report.java"), Path.of("Report.java"), Path.of("Report.java"),
                            Path.of("Events.java"), Path.of("Events.java"));
        });
    }

    @Test
    public void arraysSlicesMapViewsAndConcurrentCollectionsHaveDistinctCosts() {
        String code = """
                import java.util.*;
                import java.util.concurrent.*;
                import java.util.stream.*;
                class Batch {
                    public void run(List<Integer> rows, Integer[] array, int[] primitive,
                                    ConcurrentHashMap<Integer, Integer> active) {
                        Map<Integer, Integer> map = new HashMap<>(active);
                        Set<Integer> ids = new HashSet<>(rows);
                        for (Integer row : rows) {
                            use(Arrays.stream(array).anyMatch(row::equals));
                            use(Arrays.stream(array, 0, 5).toList());
                            use(Arrays.stream(primitive).sum());
                            use(Stream.of(primitive).toList());
                            use(Stream.of(array).anyMatch(row::equals));
                            use(map.values().stream().map(Object::toString).count());
                            use(active.values().stream().map(Object::toString).count());
                            use(ids.stream().sorted().count());
                            use(Collections.unmodifiableList(rows).stream().filter(row::equals).count());
                            use(rows.subList(1, rows.size()).stream().mapToInt(Integer::intValue).sum());
                            use(rows.subList(0, 3).stream().max(Integer::compare));
                            use(rows.subList(1, rows.size()).stream().count());
                            use(Collections.unmodifiableSet(ids).stream().anyMatch(row::equals));
                            Map<Integer, Integer> LOOKUP = map;
                            use(LOOKUP.values().stream().filter(row::equals).toList());
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(stream, code)).containsExactly(10, 12, 14, 16, 18, 22, 24);
        assertThat(RuleTests.lines(aggregate, code)).containsExactly(19);
    }

    @Test
    public void oneAdviceForOneLookupAndNoWarningForAnUncalledMapperOrShortInput() {
        String code = """
                import java.util.*;
                class Batch {
                    public boolean find(List<Item> items, String id) {
                        return items.stream().anyMatch(i -> i.getId().equals(id));
                    }
                    public void run(List<String> rows, List<Item> data) {
                        rows.stream().map(id -> find(data, id)).count();
                        if (data.size() <= 8) {
                            for (String key : rows) {
                                use(find(data, key));
                            }
                        }
                        for (String row : rows) {
                            use(find(data, row));
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(stream, code)).isEmpty();
        assertThat(RuleTests.lines(lookup, code)).containsExactly(14);
    }

    @Test
    public void staticImportsAreResolvedButUserMethodsAndShortLoopsAreIgnored() {
        String code = """
                import java.util.*;
                import static java.util.Collections.max;
                class Batch {
                    public void run(List<Integer> rows, List<Integer> data) {
                        for (Integer item : rows) {
                            use(max(data));
                            use(Prices.max(data));
                            use(Collections.min(data.subList(1, 3)));
                        }
                        for (int i = 0; i < 2; i++) {
                            use(Collections.max(data));
                        }
                    }
                }
                """;
        assertThat(RuleTests.check(aggregate, code)).extracting(Violation::line).containsExactly(6);
    }
    @Test
    public void treeSetOnlyElidesNaturalSortWhenItsComparatorAllowsIt() {
        String code = """
                import java.util.*;
                class Batch {
                    public void print(List<String> labels, List<String> data, SortedSet<String> source) {
                        Set<String> ordered = new TreeSet<>(data);
                        Set<String> custom = new TreeSet<>(source);
                        for (String label : labels) {
                            emit(Collections.unmodifiableSet(ordered).stream().sorted().limit(2).toList());
                            emit(custom.stream().sorted().limit(2).toList());
                            emit(ordered.stream().sorted(Comparator.reverseOrder()).limit(2).toList());
                            emit(ordered.stream().map(String::strip).sorted().limit(2).toList());
                            emit(ordered.stream().filter(label::equals).sorted().limit(2).toList());
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(stream, code)).containsExactly(8, 9, 10, 11);
    }
}

package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.GroupedForCountRule;
import ru.akvine.zond.rules.streams.IntermediateCollectionRule;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class MaterializationPrecisionTest {
    private final IntermediateCollectionRule intermediate = new IntermediateCollectionRule();
    private final GroupedForCountRule groups = new GroupedForCountRule();

    @Test
    public void savedListReturnedArrayOrStreamParameterAreResolved() {
        String code = """
                import java.util.*;
                import java.util.stream.*;
                import static java.util.stream.Collectors.*;
                class Batch {
                    public void run(List<String> items, Stream<String> events) {
                        List<String> copy = items.stream().filter(String::isBlank).collect(toUnmodifiableList());
                        List<String> alias = copy;
                        report(alias.size());
                        report(items.stream().toArray(String[]::new).length);
                        report(items.stream().toArray()[0]);
                        report(items.stream().toList().getFirst());
                        report(items.stream().toList().stream().anyMatch(String::isBlank));
                        Stream<String> names = items.stream().filter(s -> !s.isBlank());
                        report(names.collect(java.util.stream.Collectors.toList()).isEmpty());
                        report(events.toList().contains("item"));
                    }
                }
                """;
        assertThat(RuleTests.lines(intermediate, code)).containsExactly(8, 9, 10, 11, 12, 14, 15);
    }

    @Test
    public void doesNotSuggestRemovingRequiredSnapshotsReusedValuesOrEffects() {
        String code = """
                import java.util.*;
                import java.util.stream.*;
                class Batch {
                    public void run(List<String> data, List<String> keys, Set<String> seen) {
                        List<String> copy = data.stream().toList();
                        data.clear();
                        report(copy.stream().count());
                        List<String> saved = keys.stream().toList();
                        report(saved.size());
                        data.addAll(saved);
                        List<String> index = data.stream().toList();
                        for (String key : keys) {
                            report(index.contains(key));
                        }
                        report(data.stream().peek(System.out::println).toList().size());
                        report(data.stream().filter(seen::add).collect(Collectors.toList()).isEmpty());
                        report(data.stream().collect(Collectors.toSet()).size());
                        report(data.stream().toList().get(1));
                        report(data.toArray().length);
                        report(keys.stream().limit(2).toList().size());
                        List<String> more = keys.stream().toList();
                        report(more.size());
                        register(more::contains);
                        List<String> snapshot = data.stream().toList();
                        register(() -> snapshot.size());
                    }
                }
                """;
        assertThat(RuleTests.check(intermediate, code)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return chunks.get(4).size();",
            "return chunks.values().stream().mapToInt(List::size).max();",
            "return chunks.values().stream().collect(summarizingInt(values -> values.size()));",
            "Map<Integer,Integer> out = new HashMap<>(); chunks.forEach((key, rows) -> out.put(key, rows.size())); return out;",
            "return chunks.entrySet().stream().collect(toMap(Map.Entry::getKey, item -> item.getValue().size()));",
            "int max = 0; for (List<String> rows : chunks.values()) { max = Math.max(max, rows.size()); } return max;",
            "int n = 0; for (Map.Entry<Integer,List<String>> entry : chunks.entrySet()) { n += entry.getValue().size(); } return n;"
    })
    public void groupListIsUsedExclusivelyForCounting(String query) {
        for (String collector : List.of("groupingBy(String::length)", "groupingBy(String::length, toList())",
                "groupingByConcurrent(String::length)", "groupingBy(String::length, LinkedHashMap::new, toList())",
                "groupingBy(String::length, mapping(Function.identity(), toList()))")) {
            assertThat(RuleTests.lines(groups, grouped(collector, query))).as(collector).containsExactly(7);
        }
    }

    @Test
    public void directDownstreamAndCounterAgreeOnActualGroups() {
        List<Integer> data = IntStream.range(0, 4096).boxed().toList();
        Map<Integer, Integer> sizes = data.stream().collect(Collectors.groupingBy(i -> i % 11,
                Collectors.collectingAndThen(Collectors.toList(), List::size)));
        Map<Integer, Integer> counters = data.stream().collect(Collectors.groupingBy(i -> i % 11,
                Collectors.summingInt(i -> 1)));
        assertThat(sizes).isEqualTo(counters);
        String code = """
                import java.util.*;
                import java.util.stream.*;
                import static java.util.stream.Collectors.*;
                class Stats {
                    public Object run(List<Integer> data) {
                        Collector<Integer, ?, Integer> measure = collectingAndThen(toList(), List::size);
                        return data.stream().collect(groupingByConcurrent(i -> i % 11, measure));
                    }
                }
                """;
        assertThat(RuleTests.lines(groups, code)).containsExactly(7);
        assertThat(RuleTests.lines(groups, code.replace("List::size", "List::getFirst"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return chunks;",
            "return chunks.size();",
            "return chunks.get(1).getFirst();",
            "return chunks.get(1).size() + chunks.get(2).getFirst().length();",
            "chunks.forEach((k,v) -> report(v, v.size())); return 0;",
            "return chunks.entrySet().stream().collect(toMap(e -> e.getValue().get(0), e -> e.getValue().size()));",
            "return chunks.values().stream().mapToInt(list -> list.size() + list.get(0).length()).sum();",
            "store(chunks); return chunks.values().stream().mapToInt(List::size).sum();"
    })
    public void groupsEscapeOrTheContentsAreUsed(String query) {
        assertThat(RuleTests.check(groups, grouped("groupingBy(String::length)", query))).isEmpty();
    }

    @Test
    public void otherCollectorsAndSmallInputsHaveDifferentSemantics() {
        String query = "return chunks.get(1).size();";
        String code = grouped("groupingBy(String::length)", query);
        assertThat(RuleTests.check(groups, code.replace("items.stream()", "items.stream().limit(4)"))).isEmpty();
        assertThat(RuleTests.check(groups, code.replace("groupingBy", "Other.groupingBy"))).isEmpty();
        assertThat(RuleTests.check(groups, grouped("groupingBy(String::length, toSet())", query)
                .replace("Map<Integer, List<String>>", "Map<Integer, Set<String>>"))).isEmpty();
        assertThat(RuleTests.check(groups, grouped("groupingBy(String::length, mapping(this::save, toList()))", query)))
                .isEmpty();
    }

    public static String grouped(String collector, String query) {
        return """
                import java.util.*;
                import java.util.function.*;
                import java.util.stream.*;
                import static java.util.stream.Collectors.*;
                class Stats {
                    public Object run(List<String> items) {
                        Map<Integer, List<String>> chunks = items.stream().collect(%s);
                        %s
                    }
                }
                """.formatted(collector, query);
    }

    @Test
    public void preservesSnapshotsBeforeMutationAndBeforeWaitingForConcurrentTasks() {
        String code = """
                import java.util.*;
                import java.util.concurrent.*;
                class Batch {
                    public void run(ExecutorService pool, List<Task> jobs, Model table, Context db, List<String> data) {
                        List<Future<?>> work = jobs.stream().map(task -> pool.submit(task)).toList();
                        work.forEach(future -> waitFor(future));
                        List<CompletableFuture<Void>> group = jobs.stream().map(CompletableFuture::runAsync).toList();
                        group.stream().map(CompletableFuture::join).toList();
                        List<Row> selected = db.getModified().stream().filter(Row::active).toList();
                        selected.forEach(db::evict);
                        List<Integer> ids = table.getColumns().stream().map(Column::id).toList();
                        ids.forEach(table::removeColumn);
                        table.getColumns().stream().filter(Column::visible).toList().forEach(table::hide);
                        table.getColumns().stream().filter(Column::visible).toList().forEach(c -> table.hide(c));
                        data.stream().filter(String::isBlank).toList().forEach(System.out::println);
                    }
                }
                """;
        assertThat(RuleTests.lines(intermediate, code)).containsExactly(15);
    }
}

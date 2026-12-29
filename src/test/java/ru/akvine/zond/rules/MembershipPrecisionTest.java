package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.IndexOfInLoopRule;
import ru.akvine.zond.rules.performance.ListContainsInLoopRule;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class MembershipPrecisionTest {
    private final ListContainsInLoopRule contains = new ListContainsInLoopRule();
    private final IndexOfInLoopRule positions = new IndexOfInLoopRule();

    public record Key(int value, AtomicInteger comparisons) {
        @Override
        public int hashCode() {
            return value;
        }

        @Override
        public boolean equals(Object input) {
            comparisons.incrementAndGet();
            return input instanceof Key key && value == key.value;
        }
    }

    @Test
    public void verifiesTheAsymptoticCostByCountingRealComparisons() {
        for (int size : List.of(32, 64, 128)) {
            AtomicInteger comparisons = new AtomicInteger();
            List<Key> rows = IntStream.range(0, size).mapToObj(i -> new Key(i, comparisons)).toList();
            List<Key> keys = IntStream.range(size, 2 * size).mapToObj(i -> new Key(i, comparisons)).toList();
            assertThat(rows.stream().filter(Collections.unmodifiableList(keys)::contains).count()).isZero();
            assertThat(comparisons.getAndSet(0)).isEqualTo(size * size);
            assertThat(rows.stream().filter(new HashSet<>(keys)::contains).count()).isZero();
            assertThat(comparisons.get()).isZero();
            assertThat(rows.stream().map(keys::contains).count()).isEqualTo(size);
            assertThat(comparisons.get()).isZero();
            assertThat(rows.stream().mapToInt(keys::lastIndexOf).sum()).isEqualTo(-size);
            assertThat(comparisons.get()).isEqualTo(size * size);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"items", "items.reversed()", "Collections.unmodifiableList(items)",
            "Collections.synchronizedList(items)", "items.subList(0, items.size())", "Arrays.asList(input)"})
    public void followsSearchesAcrossViewsAndReferences(String source) {
        String code = """
                import java.util.*;
                class Check {
                    public void filter(List<String> items, String[] input, List<String> queries) {
                        queries.stream().filter(%1$s::contains).toList();
                        queries.removeIf(q -> %1$s.contains(q));
                        queries.stream().mapToInt(%1$s::indexOf).sum();
                        queries.stream().mapToInt(q -> %1$s.lastIndexOf(q)).sum();
                    }
                }
                """.formatted(source);
        assertThat(RuleTests.lines(contains, code)).containsExactlyInAnyOrder(4, 5);
        assertThat(RuleTests.lines(positions, code)).containsExactlyInAnyOrder(6, 7);
    }

    @Test
    public void mapKeysAndSetWrappersKeepTheirDifferentLookupCost() {
        String code = """
                import java.util.*;
                import java.util.concurrent.*;
                class Lookup {
                    public void test(List<String> inputs, Set<String> names, Map<String, String> index) {
                        Collection<String> values = index.values();
                        Collection<String> keys = index.keySet();
                        inputs.removeIf(values::contains);
                        inputs.removeIf(keys::contains);
                        inputs.removeIf(index::containsValue);
                        inputs.removeIf(index::containsKey);
                        inputs.removeIf(Collections.unmodifiableCollection(names)::contains);
                        Queue<String> queue = new ArrayDeque<>(names);
                        Set<String> copies = new CopyOnWriteArraySet<>(names);
                        inputs.removeIf(queue::contains);
                        inputs.removeIf(copies::contains);
                    }
                }
                """;
        assertThat(RuleTests.lines(contains, code)).containsExactly(7, 9, 14, 15);
    }

    @Test
    public void checksBothBoundsAndWhetherTheStageRuns() {
        String code = """
                import java.util.*;
                class Lookup {
                    public void test(List<String> inputs, List<String> choices) {
                        List<String> two = List.of("start", "end");
                        List<String> copy = new ArrayList<>(two);
                        inputs.stream().filter(copy::contains).toList();
                        copy.stream().filter(choices::contains).toList();
                        copy.removeIf(choices::contains);
                        inputs.subList(0, 2).removeIf(choices::contains);
                        inputs.stream().limit(2).filter(choices::contains).toList();
                        inputs.stream().filter(choices::contains).limit(2).toList();
                        inputs.stream().map(choices::contains).count();
                        inputs.stream().filter(x -> true).map(choices::contains).count();
                        List<String> growing = new ArrayList<>();
                        for (String x : inputs) {
                            report(growing.contains(x));
                            growing.add(x.trim());
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(contains, code)).containsExactlyInAnyOrder(11, 13, 16);
    }

    @Test
    public void followsSavedPredicatesToTheirUsesOnly() {
        String code = """
                import java.util.*;
                import java.util.function.*;
                import java.util.stream.*;
                class Lookup {
                    public void test(List<String> inputs, List<String> choices) {
                        Predicate<String> saved = choices::contains;
                        Predicate<String> ignored = choices::contains;
                        Predicate<String> pending = v -> choices.contains(v);
                        Consumer<String> consumer = v -> report(choices.contains(v));
                        Stream<String> unused = inputs.stream().filter(pending);
                        inputs.removeIf(saved.negate());
                        inputs.forEach(consumer);
                        inputs.stream().filter(Predicate.not(choices::contains)).toList();
                        Optional.of("first").filter(choices::contains);
                    }
                }
                """;
        assertThat(RuleTests.lines(contains, code)).containsExactlyInAnyOrder(6, 9, 13);
    }

    @Test
    public void sizesVarargsAtTheirCallSitesAndDoesNotIncludeLiteralArgumentsInReports() {
        String code = """
                import java.util.*;
                class Lookup {
                    public void invoke(List<String> values, String[] input) {
                        filter(values, input);
                    }
                    public void filter(List<String> values, String... chosen) {
                        List<String> selected = new ArrayList<>(Arrays.asList(chosen));
                        for (String value : values) {
                            report(selected.contains("unit-marker-123"));
                        }
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(contains, code);
        assertThat(findings).extracting(Violation::line).containsExactly(9);
        assertThat(findings.getFirst().message()).doesNotContain("unit-marker");
        assertThat(RuleTests.check(contains, code.replace("filter(values, input)", "filter(values, \"first\", \"last\")"))).isEmpty();
    }
}

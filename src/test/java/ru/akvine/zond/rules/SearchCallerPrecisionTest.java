package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.FrequencyInLoopRule;
import ru.akvine.zond.rules.performance.IndexOfInLoopRule;
import ru.akvine.zond.rules.performance.ListContainsInLoopRule;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class SearchCallerPrecisionTest {
    private final ListContainsInLoopRule membership = new ListContainsInLoopRule();
    private final IndexOfInLoopRule position = new IndexOfInLoopRule();
    private final FrequencyInLoopRule frequency = new FrequencyInLoopRule();

    @Test
    public void tracesAnInterfaceParameterToTheListPassedThroughAReorderedWrapper() {
        Map<String, String> project = Map.of(
                "Lookup.java", """
                import java.util.*;
                public class Lookup {
                    public static boolean has(Collection<String> choices, String code) {
                        Collection<String> alias = choices;
                        return alias.contains(code);
                    }
                }
                """,
                "Route.java", """
                import java.util.*;
                public class Route {
                    public static boolean accept(String key, Collection<String> options) {
                        return Lookup.has(options, key);
                    }
                }
                """,
                "Report.java", """
                import java.util.*;
                public class Report {
                    public Report(List<String> codes, List<String> options) {
                        for (String code : codes) {
                            emit(Route.accept(code, options));
                        }
                    }
                }
                """);
        assertThat(RuleTests.checkProject(membership, project)).singleElement().satisfies(finding -> {
            assertThat(finding.line()).isEqualTo(5);
            assertThat(finding.steps()).isEmpty();
        });
        membership.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.checkProject(membership, project)).singleElement().satisfies(finding -> {
            assertThat(finding.steps()).extracting(step -> step.file().getFileName())
                    .containsExactly(Path.of("Report.java"), Path.of("Report.java"), Path.of("Report.java"),
                            Path.of("Route.java"), Path.of("Lookup.java"));
            assertThat(finding.steps()).extracting(Violation.Step::line).containsExactly(3, 4, 5, 4, 5);
        });
    }

    @Test
    public void distinguishesOneCatalogFromADifferentCatalogForEachRow() {
        String code = """
                import java.util.*;
                class Catalog {
                    private final List<String> entries;
                    public Catalog(List<String> entries) { this.entries = entries; }
                    public boolean shared(String id) { return entries.contains(id); }
                    public boolean separate(String id) { return entries.contains(id); }
                    public void build(Catalog common, List<Catalog> rows) {
                        for (Catalog row : rows) {
                            send(common.shared(row.toString()));
                            send(row.separate("fixed"));
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(membership, code)).containsExactly(5);
    }

    @Test
    public void keepsSeparateSourcesAndBoundedCallsOutOfTheResult() {
        String code = """
                import java.util.*;
                class Report {
                    public boolean has(Collection<String> choices, String code) {
                        return choices.contains(code);
                    }
                    public boolean wraps(Collection<String> choices, String code) {
                        return has(choices, code);
                    }
                    public void test(List<String> codes, Set<String> keys, List<String> options) {
                        List<String> constants = List.of("start", "end");
                        for (String code : codes) {
                            List<String> own = rowsOf(code);
                            send(has(own, code));
                            send(wraps(constants, code));
                            send(has(keys, code));
                            send(has(options.subList(1, 3), code));
                        }
                        codes.stream().map(c -> wraps(options, c)).count();
                        codes.stream().map(c -> wraps(options, c)).findFirst();
                        codes.stream().limit(2).filter(c -> wraps(options, c)).toList();
                        codes.stream().filter(c -> has(options, c));
                        for (String code : codes) {
                            send(has(options, code));
                            break;
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(membership, code)).isEmpty();
    }

    @Test
    public void recognizesRepeatedFrequencyEvenOnSetsWithoutExposingLiteralArguments() {
        String code = """
                import java.util.*;
                import java.util.function.*;
                import static java.util.Collections.frequency;
                class Report {
                    public int amount(Set<String> labels, String code) {
                        return frequency(labels, code);
                    }
                    public void test(List<String> codes, Set<String> labels) {
                        codes.forEach(code -> send(amount(labels, code)));
                        Predicate<String> absent = code -> frequency(labels, "sensitive-value") == 0;
                        codes.removeIf(absent.negate());
                        codes.stream().map(code -> frequency(labels, code)).count();
                        codes.stream().filter(s -> true).map(code -> frequency(labels, code)).count();
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(frequency, code);
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(6, 10, 13);
        assertThat(findings).allSatisfy(finding -> assertThat(finding.message()).doesNotContain("sensitive-value"));
        frequency.setTargetJava(8);
        assertThat(RuleTests.lines(frequency, code)).containsExactlyInAnyOrder(6, 10, 12, 13);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rows.sort(Comparator.comparingInt(order::indexOf));",
            "Collections.sort(rows, Comparator.comparingInt(order::lastIndexOf));",
            "Arrays.sort(rows.toArray(String[]::new), Comparator.comparingInt(order::indexOf));",
            "rows.stream().sorted(Comparator.comparingInt(s -> order.indexOf(s))).findFirst();",
            "rows.stream().min(Comparator.comparingInt(order::indexOf));",
            "rows.stream().collect(Collectors.maxBy(Comparator.comparingInt(order::indexOf)));",
            "rows.stream().collect(Collectors.collectingAndThen(Collectors.groupingBy(order::indexOf), Map::size));",
            "rows.stream().collect(Collectors.toMap(Function.identity(), order::indexOf));",
            "rows.stream().collect(Collectors.mapping(order::indexOf, Collectors.toSet()));",
            "Comparator<String> positions = Comparator.comparingInt(order::indexOf); rows.sort(positions.reversed());",
            "Function<String, Integer> byOrder = order::indexOf; rows.sort(Comparator.comparing(byOrder));",
            "rows.sort(Comparator.comparingInt(String::length).thenComparingInt(order::indexOf));"
    })
    public void usesTheActualDataConsumer(String statement) {
        assertThat(RuleTests.lines(position, comparatorExample(statement))).containsExactly(6);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Comparator<String> positions = Comparator.comparingInt(order::indexOf);",
            "rows.stream().sorted(Comparator.comparingInt(order::indexOf));",
            "rows.stream().sorted(Comparator.comparingInt(order::indexOf)).count();",
            "rows.stream().limit(2).sorted(Comparator.comparingInt(order::indexOf)).toList();",
            "rows.subList(2, 4).sort(Comparator.comparingInt(order::indexOf));",
            "Arrays.sort(rows.toArray(String[]::new), 0, 3, Comparator.comparingInt(order::indexOf));",
            "rows.stream().limit(1).collect(Collectors.groupingBy(order::indexOf));",
            "Function<String, Integer> single = order::indexOf; send(single.apply(rows.get(0)));",
            "rows.stream().collect(Collectors.collectingAndThen(Collectors.joining(), order::indexOf));",
            "Collectors.groupingBy(order::indexOf);"
    })
    public void doesNotAssumeThatCreatingAComparatorOrCollectorRunsIt(String statement) {
        assertThat(RuleTests.lines(position, comparatorExample(statement))).isEmpty();
    }

    public static String comparatorExample(String statement) {
        return """
                import java.util.*;
                import java.util.stream.*;
                import java.util.function.*;
                class Rankings {
                    public void test(List<String> rows, List<String> order) {
                        %s
                    }
                }
                """.formatted(statement);
    }

    @Test
    public void verifiesGrowthByCountingComparisonsInTheJdkWithoutAWallClockThreshold() {
        int small = comparisons(32);
        int large = comparisons(128);
        assertThat(small).isPositive();
        assertThat(large).isGreaterThan(small * 8);
    }

    public static int comparisons(int size) {
        AtomicInteger comparisons = new AtomicInteger();
        List<SearchKey> order = IntStream.range(0, size).mapToObj(i -> new SearchKey(i, comparisons)).toList();
        List<SearchKey> rows = new ArrayList<>(IntStream.range(size, 2 * size)
                .mapToObj(i -> new SearchKey(i, comparisons)).toList());
        Collections.sort(rows, Comparator.comparingInt(order::indexOf));
        return comparisons.get();
    }

    public record SearchKey(int key, AtomicInteger comparisons) {
        @Override
        public int hashCode() {
            return key;
        }

        @Override
        public boolean equals(Object input) {
            comparisons.incrementAndGet();
            return input instanceof SearchKey other && key == other.key;
        }
    }

    @Test
    public void specializesConstructorAndMethodParametersAtTheCallSite() {
        String code = """
                import java.util.*;
                class Check {
                    public Check(Collection<String> items, List<String> rows) {
                        for (String row : rows) {
                            emit(accept(items, row));
                        }
                    }
                    public boolean accept(Collection<String> items, String value) {
                        return items.contains(value);
                    }
                    public void build(List<String> rows, List<String> data) {
                        new Check(data, rows);
                    }
                }
                """;
        assertThat(RuleTests.lines(membership, code)).containsExactly(9);
        assertThat(RuleTests.lines(membership, code.replace("new Check(data,", "new Check(new HashSet<>(data),")))
                .isEmpty();
        assertThat(RuleTests.lines(membership, code.replace("new Check(data,", "new Check(List.of(\"A\"),")))
                .isEmpty();
    }

    @Test
    public void bindsTheReceiverOfASavedReferenceToItsOwnConstructor() {
        String code = """
                import java.util.*;
                import java.util.function.*;
                class Lookup {
                    private final List<String> keys;
                    public Lookup(String label, List<String> data) { this.keys = data; }
                    public boolean accept(String key) { return keys.contains(key); }
                    public void run(List<String> rows, List<String> all) {
                        Lookup small = new Lookup("short", all.subList(1, 3));
                        Lookup large = new Lookup("full", all);
                        Predicate<String> test = large::accept;
                        rows.removeIf(small::accept);
                        rows.stream().filter(test).toList();
                    }
                }
                """;
        assertThat(RuleTests.lines(membership, code)).containsExactly(6);
        assertThat(RuleTests.lines(membership, code.replace("large::accept", "small::accept"))).isEmpty();
    }
}

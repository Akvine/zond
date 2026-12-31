package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.rules.performance.ExpensiveSortKeyRule;
import ru.akvine.zond.rules.performance.TopKSortRule;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class SortingCostPrecisionTest {
    private final TopKSortRule prefix = new TopKSortRule();
    private final ExpensiveSortKeyRule keys = new ExpensiveSortKeyRule();

    @Test
    public void computesTheRequiredNumberOfElementsAcrossPipelineAliasesAndPages() {
        String source = program("""
                rows.stream().sorted().skip(20).limit(10).toList();
                Stream<String> ranked = rows.stream().sorted();
                ranked.map(String::length).limit(8).toArray();
                rows.stream().sorted().skip(2).findFirst();
                rows.stream().sorted().limit(7).skip(1).limit(2).toList();
                rows.stream().sorted().limit(1).toList();
                """);
        assertThat(RuleTests.check(prefix, source)).extracting(issue -> issue.message().split("K = ")[1].split(" ")[0])
                .containsExactly("30", "8", "3", "3", "1");
        prefix.setSettings(RuleSettings.of(Map.of("TopKSortRule.max-prefix-size", "3")));
        assertThat(RuleTests.check(prefix, source)).hasSize(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rows.stream().sorted().findFirst();",
            "rows.stream().sorted().toList();",
            "rows.stream().sorted().limit(5);",
            "rows.stream().sorted().limit(5).count();",
            "rows.stream().sorted().filter(s -> !s.isEmpty()).limit(5).toList();",
            "rows.stream().limit(3).sorted().limit(1).toList();",
            "rows.subList(1, 3).stream().sorted().limit(1).toList();",
            "rows.stream().sorted().limit(rows.size()).toList();",
            "rows.stream().sorted().skip(Long.MAX_VALUE).limit(5).toList();",
            "IntStream.range(0, 1000).sorted().limit(5).toArray();",
            "new TreeSet<>(rows).stream().sorted().limit(5).toList();",
            "new TreeSet<>(rows).stream().sorted(Comparator.reverseOrder()).limit(5).toList();",
            "other.sorted().limit(4).toList();"
    })
    public void leavesFullResultsShortInputsAndUnrelatedMethodsAlone(String operation) {
        assertThat(RuleTests.check(prefix, program(operation))).isEmpty();
    }

    @Test
    public void sortingDependsOnTheTerminalOperationAndTargetJdk() {
        String source = program("rows.stream().sorted().limit(5).count();");
        prefix.setTargetJava(8);
        assertThat(RuleTests.check(prefix, source)).hasSize(1);
        prefix.setTargetJava(21);
        assertThat(RuleTests.check(prefix, source)).isEmpty();
        assertThat(RuleTests.check(prefix, program("rows.stream().filter(s -> true).sorted().limit(5).count();")))
                .hasSize(1);
        assertThat(RuleTests.check(prefix, program("rows.parallelStream().sorted().limit(5).count();"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rows.sort(Comparator.comparing(LocalDate::parse));",
            "rows.sort(java.util.Comparator.comparing(java.time.LocalDate::parse));",
            "Collections.sort(rows, Comparator.comparing(Report::date));",
            "rows.sort(Comparator.comparing(s -> date(s)));",
            "rows.sort(Comparator.comparing((String s) -> s.replaceAll(\"-\", \"\")));",
            "rows.sort(Comparator.comparingInt(Integer::parseInt));",
            "rows.sort(Comparator.comparing(BigDecimal::new));",
            "rows.sort(Comparator.comparing(s -> new BigDecimal(s)));",
            "rows.sort((a,b) -> Integer.compare(Integer.parseInt(a), Integer.parseInt(b)));",
            "rows.sort(Comparator.comparingInt(String::length).thenComparing(UUID::fromString));",
            "Arrays.sort(rows.toArray(String[]::new), Comparator.comparing(UUID::fromString));",
            "rows.stream().sorted(Comparator.comparing(LocalDate::parse)).toList();",
            "Function<String, LocalDate> date = LocalDate::parse; rows.sort(Comparator.comparing(date));",
            "Comparator<String> order = Comparator.comparing(Report::date); rows.sort(order.reversed());"
    })
    public void recognizesCostlyKeyWorkAndReportsItOncePerSort(String operation) {
        assertThat(RuleTests.check(keys, program(operation))).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("один раз на элемент"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rows.sort(Comparator.comparingInt(String::length));",
            "rows.stream().map(LocalDate::parse).sorted().toList();",
            "rows.stream().max(Comparator.comparing(LocalDate::parse));",
            "rows.stream().sorted(Comparator.comparing(LocalDate::parse)).count();",
            "rows.stream().limit(2).sorted(Comparator.comparing(LocalDate::parse)).toList();",
            "rows.stream().sorted(Comparator.comparing(LocalDate::parse));",
            "Comparator<String> stored = Comparator.comparing(LocalDate::parse);",
            "Map<String,LocalDate> parsed = read(); rows.sort(Comparator.comparing(parsed::get));",
            "rows.sort(Comparator.comparing(VendorDate::parse));",
            "rows.sort(Comparator.comparing(String::valueOf));"
    })
    public void rejectsCheapKeysAndNonSortingOperations(String operation) {
        assertThat(RuleTests.check(keys, program(operation))).isEmpty();
    }

    @Test
    public void verifiesThatSortingByCachedValuesPreservesTheOrderingAndEvaluatesEachKeyOnce() {
        List<Integer> input = new ArrayList<>(IntStream.range(0, 512).boxed().toList());
        Collections.shuffle(input, new Random(87));
        AtomicInteger evaluations = new AtomicInteger();
        List<Integer> result = input.stream().sorted(Comparator.comparingInt(value -> {
            evaluations.incrementAndGet();
            return value % 23;
        })).toList();
        assertThat(evaluations.get()).isGreaterThan(input.size() * 4);
        evaluations.set(0);
        List<Integer> cached = input.stream().map(value -> {
            evaluations.incrementAndGet();
            return Map.entry(value, value % 23);
        }).sorted(Map.Entry.comparingByValue()).map(Map.Entry::getKey).toList();
        assertThat(cached).containsExactlyElementsOf(result);
        assertThat(evaluations.get()).isEqualTo(input.size());
    }

    public static String program(String operation) {
        return """
                import java.util.*;
                import java.util.stream.*;
                import java.util.function.*;
                import java.time.LocalDate;
                import java.math.BigDecimal;
                class Report {
                    public static LocalDate date(String value) { return LocalDate.parse(value); }
                    public void build(List<String> rows) {
                        %s
                    }
                }
                """.formatted(operation);
    }
}

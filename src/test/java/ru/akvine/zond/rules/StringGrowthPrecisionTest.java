package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.StringConcatenationInLoopRule;
import ru.akvine.zond.rules.performance.StringReductionRule;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class StringGrowthPrecisionTest {
    private final StringReductionRule reduction = new StringReductionRule();
    private final StringConcatenationInLoopRule loop = new StringConcatenationInLoopRule();

    @ParameterizedTest
    @ValueSource(strings = {
            "rows.stream().reduce(String::concat);",
            "rows.stream().reduce((a,b) -> a+b);",
            "rows.stream().reduce((a,b) -> b+a);",
            "rows.stream().reduce((a,b) -> { return a.concat(b); });",
            "rows.stream().reduce((a,b) -> a.isEmpty() ? b : a + \",\" + b);",
            "rows.stream().reduce((a,b) -> String.join(\",\", a, b));",
            "rows.stream().reduce((a,b) -> new StringBuilder(a).append(b).toString());",
            "rows.stream().reduce((a,b) -> new StringBuilder().append(a).append(b).toString());",
            "rows.stream().reduce(Report::join);",
            "rows.stream().reduce((a,b) -> join(a,b));",
            "BinaryOperator<String> glue = String::concat; rows.stream().reduce(glue);",
            "rows.stream().collect(Collectors.reducing(\"\", Function.identity(), String::concat));",
            "rows.stream().collect(Collectors.groupingBy(String::length, Collectors.reducing((a,b) -> a + b)));",
            "Collector<String,?,Optional<String>> glue = Collectors.reducing(String::concat); rows.stream().collect(glue);",
            "Arrays.stream(rows.toArray(String[]::new)).reduce((left, right) -> left + right);"
    })
    public void detectsGrowthOfTheEntireAccumulatedValue(String operation) {
        assertThat(RuleTests.check(reduction, program(operation))).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("O(N²)", "joining", "пустого"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rows.stream().reduce((a,b) -> b);",
            "rows.stream().reduce((a,b) -> b + \",\");",
            "rows.stream().reduce((a,b) -> a.substring(0, Math.min(1, a.length())) + b);",
            "rows.stream().reduce((a,b) -> a.concat(\"\"));",
            "rows.stream().limit(2).reduce(String::concat);",
            "rows.subList(1, 3).stream().reduce((a,b) -> a+b);",
            "Collectors.reducing(String::concat);",
            "Collector<String,?,Optional<String>> glue = Collectors.reducing(String::concat);",
            "rows.stream().collect(Collectors.joining());",
            "rows.stream().map(String::length).reduce(0, (a,b) -> a + b);",
            "IntStream.range(0, 1000).reduce((a,b) -> a+b);",
            "rows.stream().map(x -> x + x).toList();"
    })
    public void rejectsTruncatedNumericUnusedAndBoundedValues(String operation) {
        assertThat(RuleTests.check(reduction, program(operation))).isEmpty();
    }

    @Test
    public void considersResetExitAndTheUnboundedOuterLoop() {
        assertThat(RuleTests.lines(loop, """
                import java.util.*;
                class Report {
                    public void build(List<String> rows) {
                        String all = "";
                        for (String row : rows) {
                            all = all.concat(row);
                            all = String.join(",", all, row);
                            for (int i = 0; i < 2; i++) {
                                all += row;
                            }
                        }
                        for (int i = 0; i < 2; i++) { all += rows.get(i); }
                        for (String row : rows) {
                            all = "";
                            all += row;
                        }
                        for (String row : rows) {
                            all += row;
                            break;
                        }
                    }
                }
                """)).containsExactly(6, 7, 9);
    }

    @Test
    public void measuresTheTotalCopiedPrefixOnAnActualSequentialReduction() {
        long first = copiedCharacters(32);
        long second = copiedCharacters(128);
        assertThat(first).isEqualTo(32L * 33 / 2);
        assertThat(second).isGreaterThan(first * 15);
    }

    public static long copiedCharacters(int size) {
        AtomicLong copied = new AtomicLong();
        List<String> data = IntStream.range(0, size).mapToObj(index -> "x").toList();
        String result = data.stream().reduce("", (prefix, item) -> {
            String next = prefix + item;
            copied.addAndGet(next.length());
            return next;
        });
        assertThat(result).isEqualTo(data.stream().collect(Collectors.joining()));
        return copied.get();
    }

    public static String program(String operation) {
        return """
                import java.util.*;
                import java.util.function.*;
                import java.util.stream.*;
                class Report {
                    public static String join(String left, String right) { return left + right; }
                    public void run(List<String> rows) {
                        %s
                    }
                }
                """.formatted(operation);
    }
}

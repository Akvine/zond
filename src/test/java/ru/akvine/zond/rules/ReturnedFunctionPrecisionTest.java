package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.ListContainsInLoopRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ReturnedFunctionPrecisionTest {
    private final ListContainsInLoopRule rule = new ListContainsInLoopRule();

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Predicate<String> | keys::contains            | rows.stream().filter(operation).count();
            Function<String, Boolean> | x -> keys.contains(x) | rows.stream().map(operation).toList();
            Consumer<String> | x -> sink(keys.contains(x)) | rows.forEach(operation);
            Supplier<Boolean> | () -> keys.contains(current()) | for (String x : rows) { sink(operation.get()); }
            """)
    public void repeatedExecutionIsDistinctFromCapturingACollection(String type, String body, String execution) {
        String source = """
                import java.util.*;
                import java.util.function.*;
                class Factory {
                    public %1$s make(Collection<String> keys) {
                        return %2$s;
                    }
                    public void compute(List<String> rows, List<String> options) {
                        %1$s operation = make(options);
                        %3$s
                    }
                }
                """.formatted(type, body, execution);
        assertThat(RuleTests.lines(rule, source)).containsExactly(8);
        assertThat(RuleTests.lines(rule, source.replace("make(options)", "make(new HashSet<>(options))"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace(execution, "store(operation);"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace(execution, "for (String row : rows) { store(make(options)); }"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"rows.stream().filter(make(keys));", "rows.stream().limit(1).filter(make(keys)).count();",
            "rows.stream().filter(make(List.of(\"a\"))).count();", "make(keys).test(\"a\");"})
    public void ignoresUnconsumedOrBoundedUse(String use) {
        String source = """
                class Factory {
                    public Predicate<String> make(List<String> keys) {
                        return keys::contains;
                    }
                    public void scan(List<String> rows, List<String> keys) {
                        %s
                    }
                }
                """.formatted(use);
        assertThat(RuleTests.lines(rule, source)).isEmpty();
    }

    @Test
    public void contextualizesEveryInvocationThroughASecondFactory() {
        String helper = """
                import java.util.*;
                import java.util.function.*;
                class Factory {
                    public Predicate<String> make(Collection<String> keys) {
                        Predicate<String> contains = keys::contains;
                        return contains.negate();
                    }
                    public Predicate<String> wrap(Collection<String> values) {
                        return make(values);
                    }
                }
                """;
        String usage = """
                import java.util.*;
                class Job {
                    Factory factory;
                    public void scan(List<String> rows, List<String> keys, Set<String> index) {
                        rows.stream().filter(factory.wrap(keys)).count();
                        rows.stream().filter(factory.wrap(index)).count();
                        rows.stream().filter(factory.make(keys)).count();
                    }
                }
                """;
        assertThat(RuleTests.checkProject(rule, Map.of("Factory.java", helper, "Job.java", usage)))
                .allSatisfy(issue -> assertThat(issue.file().toString()).endsWith("Job.java"))
                .extracting(Violation::line).containsExactlyInAnyOrder(5, 7);
    }

    @Test
    public void respectsSelectorForTwoAlternativeImplementations() {
        String code = """
                class Filters {
                    public Predicate<String> select(boolean useIndex, List<String> values) {
                        return useIndex ? new HashSet<>(values)::contains : values::contains;
                    }
                    public void run(List<String> rows, List<String> keys) {
                        rows.stream().filter(select(true, keys)).count();
                        rows.stream().filter(select(false, keys)).count();
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, code)).containsExactly(7);
    }
}

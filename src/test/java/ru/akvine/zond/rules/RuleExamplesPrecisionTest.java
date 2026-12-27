package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.examples.RuleExample;
import ru.akvine.zond.rules.examples.RuleExamples;

public class RuleExamplesPrecisionTest {
    private static Map<String, Rule> catalog;
    private static List<RuleExample> examples;

    @TempDir
    public Path work;

    @BeforeAll
    public static void loadExamples() throws ReflectiveOperationException {
        catalog = TestRuleCatalog.load().stream().collect(Collectors.toMap(Rule::code, Function.identity()));
        examples = RuleExamples.all();
    }

    @Test
    public void scenariosMatchTheRuleCatalog() {
        assertThat(examples).extracting(RuleExample::code).doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(catalog.keySet());
    }

    @TestFactory
    public Stream<DynamicTest> compareDefectAndCorrection() {
        return examples.stream().flatMap(example -> {
            Rule rule = catalog.get(example.code());
            String label = rule.code() + " " + rule.name();
            return Stream.of(
                    dynamicTest(label + " • дефект", () -> {
                        List<Violation> findings = RuleExampleRunner.check(rule, example.before(), folder(example, "before"));
                        assertThat(findings).as(label).isNotEmpty().extracting(Violation::ruleCode).containsOnly(rule.code());
                    }),
                    dynamicTest(label + " • контроль", () -> {
                        List<Violation> findings = RuleExampleRunner.check(rule, example.after(), folder(example, "after"));
                        assertThat(findings).as(label).isEmpty();
                    }));
        });
    }

    private Path folder(RuleExample example, String variant) {
        return work.resolve("rule-" + example.number()).resolve(variant);
    }
}

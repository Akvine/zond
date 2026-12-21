package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ConstraintOnWrongTypeRule;
import ru.akvine.zond.rules.logical.ConstraintWithoutValidatedRule;
import ru.akvine.zond.rules.logical.NestedDtoWithoutValidRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ValidationContextPrecisionTest {
    private final NestedDtoWithoutValidRule rule = new NestedDtoWithoutValidRule();

    @Test
    public void primitiveDefaultsAreNotAlwaysZeroAndEachDeclarationIsChecked() {
        List<Violation> findings = RuleTests.check(new ConstraintOnWrongTypeRule(), """
                class Settings {
                    @NotNull boolean active = true;
                    @NotNull int first = 27, second = 45;
                    void configure(@NotNull boolean enabled) {}
                }
                """);
        assertThat(findings).extracting(Violation::line).containsExactly(2, 3, 3, 4);
        assertThat(findings).allSatisfy(issue -> assertThat(issue.message())
                .contains("примитив не бывает null").doesNotContain("окажется 0"));
        assertThat(findings.get(2).message()).contains("second");
    }

    @Test
    public void inheritedActivationAndIncompleteManualChecks() {
        Map<String, String> files = Map.of(
                "Contract.java", "@Validated interface Contract { void run(String value); }",
                "Services.java", """
                @Service class Active implements Contract { public void run(@NotNull String value) {} }
                @Service class Conditional {
                    public void run(@NotNull String value) { if (debug) { Assert.notNull(value); } }
                }
                @Service class Incomplete {
                    public void run(@NotNull @Min(1) Integer n) { Assert.notNull(n); }
                }
                @Service class Explicit {
                    public void run(@NotNull String value) { Objects.requireNonNull(value); }
                }
                """);
        ConstraintWithoutValidatedRule constraint = new ConstraintWithoutValidatedRule();
        assertThat(RuleTests.project(files).stream().flatMap(source -> constraint.check(source).stream()))
                .extracting(Violation::line).containsExactly(3, 6);
    }

    @Test
    public void qualifiedNamesGetterChecksAndElementAnnotationsAreHandledSeparately() {
        Map<String, String> files = Map.of(
                "core/Detail.java", "package core; public class Detail { @NotNull String text; }",
                "wire/Detail.java", "package wire; public class Detail { String text; }",
                "wire/Input.java", """
                        package wire;
                        public class Input {
                            Detail other;
                            core.Detail detail;
                            @Valid public core.Detail getDetail() { return detail; }
                            java.util.List<core.@Valid Detail> items;
                            @Validated core.Detail unchecked;
                            static core.Detail shared;
                            java.util.Map<@Valid String, core.Detail> byName;
                        }
                        """,
                "Api.java", "class Api { void save(@Valid @RequestBody wire.Input data) {} }");
        assertThat(RuleTests.checkProject(rule, files)).extracting(Violation::line).containsExactly(7, 9);
    }

    @Test
    public void indirectManualValidationMustCoverEveryConstraintBeforeUse() {
        String source = """
                @Data class Period { @NotNull Date first; @NotNull Date last; }
                @Data class Input { Period period; }
                interface Api { void save(@Valid @RequestBody Input request); }
                @RestController class Service implements Api {
                    private final Checks checks;
                    public void save(Input data) {
                        checks.verify(data);
                        send(data);
                    }
                }
                class Checks {
                    private final PeriodChecks periods;
                    void verify(Input data) {
                        Assert.notNull(data);
                        if (data.getPeriod() != null) {
                            periods.check(data.getPeriod());
                        }
                    }
                }
                class PeriodChecks {
                    void check(Period range) {
                        Assert.notNull(range);
                        Assert.notNull(range.getFirst());
                        Assert.notNull(range.getLast());
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("Assert.notNull(range.getLast());", ""))).containsExactly(2);
        assertThat(RuleTests.lines(rule, source.replace("@NotNull Date last", "@NotNull @Future Date last")))
                .containsExactly(2);
        assertThat(RuleTests.lines(rule, source.replace("checks.verify(data);", "if (flag) checks.verify(data);")))
                .containsExactly(2);
        assertThat(RuleTests.lines(rule, source + "class Other { void save(@Valid Input data) {} }"))
                .containsExactly(2);
    }

    @Test
    public void contextOfTheOuterValidationDeterminesConfidence() {
        String input = """
                class Detail { @NotNull String text; }
                class Form { Detail detail; }
                @Service class Writer { void accept(@Valid Form input) {} }
                """;
        assertThat(RuleTests.check(rule, input)).singleElement().extracting(Violation::confidence)
                .isEqualTo(Confidence.SUSPICION);
        assertThat(RuleTests.check(rule, input.replace("@Service", "@Service @Validated")))
                .singleElement().extracting(Violation::confidence).isNotEqualTo(Confidence.SUSPICION);
    }
}

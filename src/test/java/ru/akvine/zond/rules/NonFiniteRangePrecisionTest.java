package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import accuracy.ReadingValidator;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.NonFiniteRangeValidationRule;

public class NonFiniteRangePrecisionTest {
    private final NonFiniteRangeValidationRule rule = new NonFiniteRangeValidationRule();

    @Test
    public void actualJavaChecksAgreeWithTheAnalyzerAndShowAPathOnRequest() throws IOException {
        ReadingValidator validator = new ReadingValidator();
        assertThat(validator.range("NaN")).isTrue();
        assertThat(validator.problems("  NaN  ")).isEmpty();
        assertThat(validator.problems("1e80")).isEmpty();
        assertThat(validator.finiteRange("NaN")).isFalse();
        assertThat(validator.positiveCheck("NaN")).isFalse();
        assertThat(validator.range("200")).isFalse();
        assertThat(validator.range("bad")).isFalse();
        String source = Files.readString(Path.of("src/test/java/accuracy/ReadingValidator.java"));
        List<Violation> issues = RuleTests.check(rule, source);
        assertThat(issues).extracting(Violation::line).containsExactly(15, 29);
        assertThat(issues).allSatisfy(issue -> {
            assertThat(issue.message()).contains("NaN", "isFinite");
            assertThat(issue.steps()).isEmpty();
            assertThat(issue.confidenceOrDefault()).isEqualTo(Confidence.PROBABLE);
        });
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.check(rule, source)).satisfiesExactly(
                first -> assertThat(first.steps()).extracting(Violation.Step::line).containsExactly(11, 15),
                second -> assertThat(second.steps()).extracting(Violation.Step::line).containsExactly(25, 29));
    }

    @Test
    public void followsAliasesThroughNegativeGuardsButAvoidsDuplicateFindings() {
        assertThat(scan("""
                double original = Double.parseDouble(raw);
                double number = original;
                if (100 < number) { throw new IllegalArgumentException(); }
                if (number <= 0) { throw new IllegalArgumentException(); }
                """)).singleElement().satisfies(issue -> assertThat(issue.message()).contains("Double.isFinite"));
        assertThat(scan("""
                float x = Float.parseFloat(raw);
                if (x < 0 && enabled) { errors.put("value", "negative"); }
                """)).singleElement().satisfies(issue -> assertThat(issue.message()).contains("Float.isFinite"));
    }

    @Test
    public void honorsBothDirectionsOfGuardsIncludingThoseAfterTheComparison() {
        for (String check : List.of(
                "if (Double.isNaN(x) || x < 0) { throw new IllegalArgumentException(); }",
                "if (x < 0 || !Double.isFinite(x)) { return false; }",
                "if (!Double.isFinite(x)) { return false; } if (x < 0) { return false; }",
                "if (x < 0) { return false; } if (Double.isNaN(x)) { return false; }",
                "if (Double.isFinite(x)) { if (x < 0) { return false; } }",
                "if (x != x || x < 0) { return false; }",
                "if (!(x >= 0)) { return false; }",
                "if (x < 0) { log.warn(raw); }",
                "if (x < 0) { return true; }")) {
            assertThat(scan("double x = Double.parseDouble(raw); " + check)).as(check).isEmpty();
        }
    }

    @Test
    public void distinguishesGuardedValuesReassignmentsAndNumericOverloads() {
        for (String code : List.of(
                "double x = Double.parseDouble(\"1.5\");",
                "if (!raw.matches(\"[0-9]+\")) { return false; } double x = Double.parseDouble(raw);",
                "double x = Double.parseDouble(raw); x = 1.0;",
                "double x = Double.valueOf(123);",
                "Double x = Double.valueOf(otherNumber);")) {
            assertThat(scan(code + " if (x < 0) { return false; }")).as(code).isEmpty();
        }
        assertThat(scan("""
                double x = Double.parseDouble(raw);
                if (!Double.isFinite(otherNumber)) { return false; }
                if (x < 0) { return false; }
                """)).hasSize(1);
        assertThat(scan("""
                double x = Double.parseDouble(raw);
                if (!Double.isFinite(x)) { return false; }
                x = Double.parseDouble(second);
                if (x < 0) { return false; }
                """)).hasSize(1);
        assertThat(scan("""
                double x = Double.parseDouble("NaN");
                if (x > 0) { return false; }
                """)).singleElement().satisfies(issue -> assertThat(issue.confidenceOrDefault())
                .isEqualTo(Confidence.CONFIRMED));
    }

    @Test
    public void recognizesTheActualJdkTypeAndTheValidationBranch() {
        assertThat(RuleTests.check(rule, """
                class Double {
                    public static double parseDouble(String text) { return 1; }
                }
                class Client {
                    public void validate(String text) {
                        double x = Double.parseDouble(text);
                        if (x < 0) { throw new IllegalArgumentException(); }
                    }
                }
                """)).isEmpty();
        assertThat(scan("""
                double x = java.lang.Double.parseDouble(raw);
                if (x < 0) { throw new IllegalArgumentException(); }
                """)).hasSize(1);
    }

    @Test
    public void reportsOneComparisonOfTwoParsedValuesOnceEvenIfTheCheckIsRepeated() {
        assertThat(scan("""
                Double low = Double.parseDouble(raw);
                Double high = Double.parseDouble(second);
                if (low != null && high != null && low > high) { errors.put("range", "bounds"); }
                if (enabled) {
                    if (low != null && high != null && low > high) { errors.put("range", "bounds"); }
                }
                """)).singleElement().satisfies(issue -> assertThat(issue.message()).contains("NaN"));
        assertThat(scan("""
                double low = Double.parseDouble(raw);
                double high = Double.parseDouble(second);
                if (Double.isNaN(low)) { return false; }
                if (low > high) { return false; }
                """)).hasSize(1);
    }

    @Test
    public void matchesAnotherParsingOfTheSameUnchangedStringButNotAnotherGetterOrAssignment() {
        assertThat(scan("""
                if (Double.isNaN(Double.parseDouble(raw))) { return false; }
                if (Double.parseDouble(raw) < 0) { return false; }
                """)).isEmpty();
        assertThat(scan("""
                double x = Double.parseDouble(raw);
                if (!Double.isFinite(Double.valueOf(raw))) { return false; }
                if (x < 0) { return false; }
                """)).isEmpty();
        assertThat(scan("""
                if (Double.isNaN(Double.parseDouble(raw))) { return false; }
                raw = second;
                if (Double.parseDouble(raw) < 0) { return false; }
                """)).hasSize(1);
        assertThat(scan("""
                if (Double.isNaN(Double.parseDouble(queue.remove()))) { return false; }
                if (Double.parseDouble(queue.remove()) < 0) { return false; }
                """)).hasSize(1);
    }

    @Test
    public void accountsForOtherPathsToTheValidationResult() {
        for (String code : List.of(
                "if (x < 0) { return false; } else if (Double.isNaN(x)) { return false; }",
                "if (x < 0) { return false; } return Double.isFinite(x);",
                "if (x < 0) { return false; } return !Double.isNaN(x) && enabled;",
                "if (x < 0) { return false; } else { return x <= 100; }",
                "if (false) { if (x < 0) { return false; } }")) {
            assertThat(completeBody("double x = Double.parseDouble(raw); " + code)).as(code).isEmpty();
        }
        assertThat(scan("""
                double x = Double.parseDouble(raw);
                if (x < 0) { return false; }
                if (enabled) { return true; }
                if (Double.isNaN(x)) { return false; }
                """)).hasSize(1);
        assertThat(scan("""
                double x = Double.parseDouble(raw);
                if (x < 0) { return false; }
                if (enabled) { return false; }
                if (Double.isNaN(x)) { return false; }
                """)).isEmpty();
    }

    @Test
    public void distinguishesPrimitiveNaNTestsFromWrapperIdentity() {
        assertThat(scan("""
                Double x = Double.valueOf(raw);
                if (x != x) { return false; }
                if (x < 0) { return false; }
                """)).hasSize(1);
        assertThat(scan("""
                Double x = Double.valueOf(raw);
                if (x.doubleValue() != x.doubleValue()) { return false; }
                if (x < 0) { return false; }
                """)).isEmpty();
        assertThat(scan("""
                double x = Double.parseDouble(raw);
                if (x < 0 || x != x) { return false; }
                """)).isEmpty();
    }

    private List<Violation> scan(String body) {
        return completeBody(body + "\nreturn true;");
    }

    private List<Violation> completeBody(String body) {
        String source = """
                import java.util.Map;
                public class Validator {
                    public boolean valid(String raw, String second, double otherNumber,
                                         Map<String, String> errors, boolean enabled, java.util.Queue<String> queue) {
                        %s
                    }
                }
                """;
        return RuleTests.check(rule, source.formatted(body));
    }
}

package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.DisabledTestWithoutReasonRule;
import ru.akvine.zond.rules.codesmell.SleepInTestRule;
import ru.akvine.zond.rules.codesmell.TestWithoutAssertionRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class JUnitIntentPrecisionTest {
    @Test
    public void javaAssertionsAndExplicitNoExceptionScenariosHaveAnExpectation() {
        String code = """
                class ApiTest {
                    @Test public void javaAssertion() { assert result.isCorrect(); }
                    @Test public void commentOnly() { execute(); /* assert result.isCorrect(); */ }
                    @Test @DisplayName("Пустые настройки не приводят к ошибкам")
                    public void toleratesEmptyInput() { run(null); }
                    @Test @DisplayName("Пустые настройки не приводят к ошибкам") public void empty() {}
                    @Test public void nested() { class Local { public void check() { assert false; } } run(); }
                }
                """;
        assertThat(RuleTests.lines(new TestWithoutAssertionRule(), code)).containsExactly(3, 6, 7);
    }

    @Test
    public void successfulVoidValidatorIsPairedByReceiverAndExpectedFailure() {
        String code = """
                class Validator { public void validate(String text) { parse(text); } }
                class InputTest {
                    private final Validator validator = new Validator();
                    private final Validator other = new Validator();
                    @Test public void accepts() { validator.validate("input"); }
                    @Test public void rejects() { assertThatThrownBy(() -> validator.validate(null)); }
                    @Test public void unrelated() { other.validate("input"); }
                    @Test public void acceptsAndContinues() { validator.validate("input"); store(); }
                }
                """;
        TestWithoutAssertionRule rule = new TestWithoutAssertionRule();
        assertThat(RuleTests.lines(rule, code)).containsExactly(7, 8);
        String predicate = code.replace("void validate(String text) { parse(text); }",
                "boolean validate(String text) { return isValid(text); }");
        assertThat(RuleTests.lines(rule, predicate)).containsExactly(5, 7, 8);
    }

    @Test
    public void distinguishJUnitVersionsMissingTestAnnotationAndConstantReasons() {
        String source = """
                import org.junit.Ignore;
                import org.junit.jupiter.api.Disabled;
                import org.junit.jupiter.api.Test;
                class ApiTest {
                    private static final String ISSUE = "TEST-100";
                    @Test @Ignore public void migrated() { run(); }
                    @Test @Disabled(ISSUE) public void documented() { run(); }
                    @Test @Disabled public void hidden() { run(); }
                    @Disabled public void testForgotten() { run(); }
                    @other.Disabled public void custom() { run(); }
                }
                """;
        DisabledTestWithoutReasonRule rule = new DisabledTestWithoutReasonRule();
        List<Violation> findings = RuleTests.check(rule, source);
        assertThat(findings).extracting(Violation::line).containsExactly(6, 8, 9);
        assertThat(findings.getFirst().message()).contains("другой версии");
        assertThat(findings.getLast().message()).contains("без аннотации теста");
        assertThat(RuleTests.lines(new TestWithoutAssertionRule(), source)).containsExactly(6);
        String enabled = source.replace("class ApiTest", "@EnableJUnit4MigrationSupport class ApiTest");
        assertThat(RuleTests.lines(new TestWithoutAssertionRule(), enabled)).isEmpty();
        assertThat(RuleTests.check(rule, enabled).getFirst().message()).doesNotContain("другой версии");
        String vintage = source.replace("org.junit.jupiter.api.Test", "org.junit.Test");
        assertThat(RuleTests.check(rule, vintage).getFirst().message()).doesNotContain("другой версии");
    }

    @Test
    public void unknownTestLibraryIsAQuestionNotAProvenMissingAssertion() {
        String code = """
                class DataTest {
                    @Test public void scenario() {
                        LibraryTest suite = new LibraryTest();
                        suite.clientTest(configuration());
                    }
                }
                """;
        assertThat(RuleTests.check(new TestWithoutAssertionRule(), code)).extracting(Violation::confidence)
                .containsExactly(Confidence.SUSPICION);
    }

    @Test
    public void distinguishElapsedTimeFromWaitingForWork() {
        String code = """
                class ApiTest {
                    @Test public void tokenExpired() throws Exception { Thread.sleep(1000); }
                    @Test public void sendMail() throws Exception { Thread.sleep(1000); }
                }
                """;
        List<Violation> results = RuleTests.check(new SleepInTestRule(), code);
        assertThat(results.getFirst().message()).contains("часы");
        assertThat(results.getLast().message()).contains("завершения");
    }

    @Test
    public void successfulConstructorRequiresAStatedCreationExpectation() {
        String code = """
                class ParserTest {
                    @Test public void nullArgumentPassedToCtorIsOk() { new Parser(null); }
                    @Test public void emptyParserCanBeCreated() { new Parser(""); }
                    @Test public void tokenCount() { new Parser("text"); }
                    @Test public void nullArgumentPassedToCtorIsOkButEmpty() {}
                    @Test public void duplicateCanBeCreated() { save(); new Parser("text"); }
                }
                """;
        assertThat(RuleTests.lines(new TestWithoutAssertionRule(), code)).containsExactly(4, 5, 6);
    }

    @Test
    public void pairedInheritedOperationsRequireTheSameReceiverAndAVoidContract() {
        String code = """
                class Parent {
                    public void build() {}
                    public void validateInput(Object[] input) {}
                }
                class Child extends Parent {}
                class QueryTest {
                    private final Child operation = new Child();
                    private final Child another = new Child();
                    @Test public void buildTwice() { operation.build(); operation.build(); }
                    @Test public void buildOnce() { operation.build(); }
                    @Test public void validateProvided() { operation.validateInput(new Object[]{1}); }
                    @Test public void buildOtherTwice() { another.build(); another.build(); }
                    @Test public void reject() {
                        assertThatExceptionOfType(IllegalArgumentException.class).isThrownBy(operation::build);
                        assertThatExceptionOfType(IllegalArgumentException.class)
                            .isThrownBy(() -> operation.validateInput(null));
                    }
                }
                """;
        TestWithoutAssertionRule rule = new TestWithoutAssertionRule();
        assertThat(RuleTests.lines(rule, code)).containsExactly(10, 12);
        String predicate = code.replace("void build() {}", "boolean build() { return false; }");
        assertThat(RuleTests.lines(rule, predicate)).containsExactly(9, 10, 12);
    }
}

package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.CommentedOutCodeRule;
import ru.akvine.zond.rules.codesmell.CyclomaticComplexityRule;
import ru.akvine.zond.rules.codesmell.DuplicateStringLiteralRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ReadabilityContextPrecisionTest {
    @Test
    public void disabledStatementsStayTogetherUntilTheNextMethod() {
        String code = """
                class Tests {
                    // @Test
                    // public void first() {
                    //     execute();
                    //
                    //     assertEquals(result, value);
                    // }
                    //
                    // @Test
                    // public void second() {
                    //     prepare();
                    //     run();
                    // }
                    public void active() { run(); }
                    // perform();
                }
                """;
        List<Violation> findings = RuleTests.check(new CommentedOutCodeRule(), code);
        assertThat(findings).extracting(Violation::line).containsExactly(4, 11, 15);
        assertThat(findings.getFirst().message()).contains("4–");
    }

    @Test
    public void formattingAndLocalMessageAliasesStillBelongToAnException() {
        String code = """
                class Service {
                    public void first(String id) { throw new RetryException(String.format("Cannot load %s", id)); }
                    public void second(String id) {
                        String message = String.format("Cannot load %s", id);
                        throw new RetryException(message);
                    }
                    public void third(String id) {
                        String message = "Cannot load %s".formatted(id);
                        log.error(message);
                        throw new RetryException(message);
                    }
                }
                """;
        assertThat(RuleTests.lines(new DuplicateStringLiteralRule(), code)).isEmpty();
    }

    @Test
    public void sharedIdIsNotMessageTextWhenItIsPassedToOtherOperations() {
        String code = """
                class Service {
                    public void first() {
                        String key = "task-name";
                        log.info(key);
                        store(key);
                        throw new RetryException(key);
                    }
                    public void second() {
                        save("task-name");
                        save("task-name");
                    }
                }
                """;
        assertThat(RuleTests.lines(new DuplicateStringLiteralRule(), code)).containsExactly(3);
    }

    @Test
    public void countNestedDecisionsExactlyOnce() {
        CyclomaticComplexityRule rule = new CyclomaticComplexityRule();
        rule.setSettings(RuleSettings.of(Map.of("jr-193.max-complexity", "1")));
        String code = """
                class Service {
                    public void run(boolean a, boolean b) {
                        if (a && b) { save(); }
                        Runnable task = () -> { if (b) { work(); } };
                        class Worker {
                            public void extra() { if (a || b) { work(); } }
                        }
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(rule, code);
        assertThat(findings).extracting(Violation::line).containsExactly(2, 6);
        assertThat(findings.getFirst().message()).contains("'run' - 4");
        assertThat(findings.getLast().message()).contains("'extra' - 3");
    }
}

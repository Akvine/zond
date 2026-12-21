package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.exceptions.BroadCatchRule;

import static org.assertj.core.api.Assertions.assertThat;

public class BroadCatchPrecisionTest {
    private final BroadCatchRule rule = new BroadCatchRule();

    @Test
    public void directAndAliasedReturnsKeepTheOriginalFailure() {
        assertThat(RuleTests.lines(rule, """
                class Captures {
                    public Throwable direct() {
                        try { run(); } catch (Throwable failure) { return failure; }
                        return null;
                    }
                    public Throwable indirect() {
                        try { run(); } catch (Exception failure) {
                            Throwable alias = failure;
                            return (alias);
                        }
                        return null;
                    }
                    public Throwable discarded() {
                        try { run(); } catch (Exception failure) {
                            Throwable alias = failure;
                            alias = null;
                            return alias;
                        }
                        return null;
                    }
                    public Throwable sometimes(boolean keep) {
                        try { run(); } catch (Throwable failure) {
                            if (keep) { return failure; }
                            return null;
                        }
                        return null;
                    }
                }
                """)).containsExactly(14, 22);
    }

    @Test
    public void onlyTreatsTheRecordedStackOfTheCaughtExceptionAsEvidence() {
        assertThat(RuleTests.lines(rule, """
                class Jobs {
                    public void execute(Exception other) {
                        try { run(); } catch (Exception e) { log.error("{} {}", e.getMessage(), e.getStackTrace()); }
                        try { run(); } catch (Exception e) { log.error("{}", other.getStackTrace()); }
                        try { run(); } catch (Exception e) { log.error("{}", e.getStackTrace().length); }
                        try { run(); } catch (Exception e) { callback.fail(e.getMessage()); }
                        try { run(); } catch (Exception e) { callback.onFailure(new Failure(e.getMessage(), e)); }
                        try { run(); } catch (Exception e) { e.printStackTrace(); }
                        try { run(); } catch (Exception e) { Runnable r = () -> e.printStackTrace(); }
                    }
                }
                """)).containsExactly(4, 5, 6, 9);
    }
}

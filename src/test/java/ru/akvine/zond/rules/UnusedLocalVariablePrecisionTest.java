package ru.akvine.zond.rules;

import java.util.List;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedLocalVariableRule;

import static org.assertj.core.api.Assertions.assertThat;

public class UnusedLocalVariablePrecisionTest {
    public List<Violation> findings(String code) {
        return RuleTests.check(new UnusedLocalVariableRule(), code);
    }

    @Test
    public void assignmentsAreNotReadsAndNeverObservedStorageHasOnlyOneDiagnostic() {
        String code = """
                class Example {
                    void run() {
                        int first = load(), second = 2, third;
                        first = 8;
                        third = 9;
                        third++;
                        consume(second);
                    }
                }
                """;
        List<Violation> results = findings(code);
        assertThat(results).extracting(Violation::line).containsExactly(3, 3);
        assertThat(results).extracting(item -> item.evidence().column()).containsExactly(13, 41);
        assertThat(results).extracting(item -> item.evidence().endColumn()).containsExactly(17, 45);
        assertThat(results.getFirst().message()).contains("'first'", "побочные эффекты");
        assertThat(results.getLast().message()).contains("'third'");
    }

    @Test
    public void deadInitializersAndStoresDependOnAllPathsToTheNextRead() {
        String code = """
                class Example {
                    int run(boolean flag) {
                        int both = load();
                        if (flag) { both = 5; } else { both = 6; }
                        int one = 7;
                        if (flag) { one = 8; }
                        int terminal = 2;
                        if (flag) {
                            terminal = log();
                            return both + one;
                        }
                        return both + one + terminal;
                    }
                }
                """;
        List<Violation> results = findings(code);
        assertThat(results).extracting(Violation::line).containsExactly(3, 9);
        assertThat(results).allMatch(item -> item.evidence().kind() == FindingEvidence.Kind.FLOW);
        assertThat(results).allMatch(item -> item.message().contains("побочные эффекты"));
    }

    @Test
    public void sameSpellingInSiblingBlocksLambdasAndNestedClassesDoesNotLeak() {
        String code = """
                class Example {
                    void run() {
                        { int value = 5; }
                        { int value = 5; consume(value); }
                        runTask(() -> { int item = 8; });
                        runTask(() -> { int item = 8; consume(item); });
                        String local = "text";
                        runTask(local::trim);
                        String capture = "done";
                        runTask(() -> consume(capture));
                        String shadowed = "outer";
                        Object ref = new Object() {
                            String shadowed;
                            public String toString() { return shadowed + capture; }
                        };
                        consume(ref);
                    }
                    Runnable field = () -> { int discarded = 4; };
                }
                """;
        assertThat(findings(code)).extracting(Violation::line).containsExactly(3, 5, 11, 18);
    }

    @Test
    public void finallyAndExceptionsCanConsumeWritesAndFinallyCanReplaceThem() {
        String code = """
                class Example {
                    void run(boolean flag) {
                        int log = 0;
                        try {
                            if (flag) { log = 1; return; }
                            check();
                        } finally {
                            consume(log);
                        }
                        int lost;
                        try { lost = 3; } finally { lost = 4; }
                        consume(lost);
                        int fallback = 7;
                        try { fallback = load(); } catch (Exception ex) { consume(fallback); }
                        consume(fallback);
                    }
                }
                """;
        assertThat(findings(code)).extracting(Violation::line).containsExactly(11);
    }

    @Test
    public void evaluationOrderCompoundWritesAndLoopBackEdgesAreRespected() {
        String code = """
                class Example {
                    int run(boolean flag, int[] buffer) {
                        int cursor = 0;
                        while (flag) {
                            consume(cursor);
                            cursor++;
                        }
                        int total = 0;
                        total += 5;
                        consume(total);
                        total++;
                        int slot = 1;
                        buffer[slot] = (slot = 2);
                        String text;
                        if ((text = read()) != null) { consume(text); }
                        int result = 5;
                        consume(result);
                        result = 7;
                        return slot;
                    }
                }
                """;
        assertThat(findings(code)).extracting(Violation::line).containsExactly(11, 18);
    }

    @Test
    public void rethrownFailureStillPublishesItsTagsThroughFinally() {
        String code = """
                class Metrics {
                    Object call(boolean enabled) {
                        String outcome = "success";
                        String exception = "none";
                        String extra = "initial";
                        try {
                            return handle(extra);
                        } catch (RuntimeException | Error failure) {
                            outcome = "failed";
                            exception = failure.getClass().getSimpleName();
                            extra = "never read";
                            throw failure;
                        } finally {
                            if (enabled) {
                                stop(timer(outcome, exception));
                            }
                        }
                    }
                    Object invoke() throws Throwable {
                        String outcome = "success";
                        String exception = "none";
                        try {
                            return invokeDelegate();
                        } catch (java.lang.reflect.InvocationTargetException wrapped) {
                            Throwable failure = wrapped.getCause();
                            outcome = "failed";
                            exception = failure.getClass().getSimpleName();
                            throw failure;
                        } finally {
                            stop(timer(outcome, exception));
                        }
                    }
                }
                """;
        List<Violation> results = findings(code);
        assertThat(results).extracting(Violation::line).containsExactly(11);
        assertThat(results.getFirst().message()).contains("'extra'");
    }

    @Test
    public void abruptCatchTransfersCompoundWritesIntoFinally() {
        String code = """
                class Example {
                    void run() {
                        int count = 0;
                        try {
                            work();
                        } catch (Exception ex) {
                            count++;
                            return;
                        } finally {
                            consume(count);
                        }
                        int attempts = 0;
                        try { attempts++; work(); } catch (Exception ex) { consume(attempts); }
                    }
                }
                """;
        assertThat(findings(code)).isEmpty();
    }

    @Test
    public void boundReferenceAndNestedAssignmentsReadOnlyTheNewValue() {
        String code = """
                class Example {
                    void run() {
                        String method = "first";
                        method = "second";
                        consume(method::trim);
                        String nested = "old";
                        if ((nested = read()) != null) { consume(nested); }
                        int first = 5;
                        do { first = 6; } while (false);
                        consume(first);
                    }
                }
                """;
        assertThat(findings(code)).extracting(Violation::line).containsExactly(3, 6, 8);
    }

    @Test
    public void normalContinuationDoesNotImportTheExceptionalEntryIntoFinally() {
        String code = """
                class Example {
                    int run() {
                        int result = 0;
                        try { result = load(); } finally { audit(); }
                        int number = 1;
                        for (;;) { number = 2; break; }
                        int checked = 4;
                        assert (checked = 5) > 0;
                        int never = 1;
                        if (false && test(never)) { work(); }
                        return result + number + checked;
                    }
                }
                """;
        assertThat(findings(code)).extracting(Violation::line).containsExactly(3, 5, 9);
    }

    @Test
    public void generatedCleanupSuppressionAndResourcesRemainIntentional() {
        String code = """
                class Example {
                    void run() {
                        @SuppressWarnings({"unchecked", "unused"}) Object spare = load();
                        @Cleanup Reader input = open();
                        try (Reader resource = open()) { work(); }
                        Reader source = open();
                        try (source) { work(); }
                        String resultIgnored = read();
                        int unreachableUse = 1;
                        if (false) { consume(unreachableUse); }
                    }
                }
                """;
        assertThat(findings(code)).extracting(Violation::line).containsExactly(9);
    }
}

package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.performance.LogConcatenationRule;
import ru.akvine.zond.rules.performance.LoggingInLoopRule;

import static org.assertj.core.api.Assertions.assertThat;

public class LoggingContextPrecisionTest {
    @Test
    public void numericParametersAreNotStringConcatenations() {
        String code = """
                class Report {
                    public void print(String prefix, int count) {
                        for (int i = 0; i < count; i++) {
                            logger.error("Attempt {} of {}", i + 1, count);
                            logger.debug("Total {}", count + 1L);
                            logger.debug("Key {}", prefix + i);
                            logger.info("Result " + (i + 1));
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new LogConcatenationRule(), code)).containsExactly(6, 7);
    }

    @Test
    public void aGuardMustImplyTheSameLevelOfTheSameLogger() {
        String code = """
                class Report {
                    public void print(String value, boolean force) {
                        if (log.isDebugEnabled()) {
                            log.debug("Value " + value);
                            log.trace("Value " + value);
                        }
                        if (log.isDebugEnabled() || force) {
                            log.debug("Forced " + value);
                        }
                        if (auditLogger.isDebugEnabled()) {
                            log.debug("Other " + value);
                        }
                        if (!log.isDebugEnabled()) {
                            return;
                        }
                        log.debug("Guarded " + value);
                    }
                }
                """;
        assertThat(RuleTests.lines(new LogConcatenationRule(), code)).containsExactly(5, 8, 11);
    }

    @Test
    public void exceptionalCompletionAndRetryAreDifferentFromLoggingForEveryItem() {
        String code = """
                class Batches {
                    public void handle(List<Task> tasks, Queue<Task> queue, Task job) {
                        tasks.forEach(task -> run(task).exceptionally(failure -> {
                            log.error("Failure", failure);
                            return null;
                        }));
                        tasks.forEach(task -> log.warn("Processing {}", task));
                        while (!queue.offer(job)) {
                            queue.poll();
                            log.warn("Retrying {}", job);
                        }
                        while (!queue.isEmpty()) {
                            log.warn("Discarding {}", queue.poll());
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new LoggingInLoopRule(), code)).containsExactly(7, 13);
    }
}

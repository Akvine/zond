package ru.akvine.zond.services;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.IntConsumer;
import ru.akvine.zond.concurrent.ParallelWork;
import ru.akvine.zond.models.IndexProfile;
import ru.akvine.zond.models.RuleTiming;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractFlowRule;
import ru.akvine.zond.rules.Rule;

/** Распределяет правила между потоками, сохраняя порядок каталога в результате и замерах. */
public final class RuleExecutor {
    private final ScanProgressListener progress;
    private final com.sun.management.ThreadMXBean allocations;

    public RuleExecutor(ScanProgressListener progress) {
        this(progress, false);
    }

    public RuleExecutor(ScanProgressListener progress, boolean measureMemory) {
        this.progress = progress;
        this.allocations = measureMemory && java.lang.management.ManagementFactory.getThreadMXBean()
                instanceof com.sun.management.ThreadMXBean bean && bean.isThreadAllocatedMemorySupported()
                && bean.isThreadAllocatedMemoryEnabled() ? bean : null;
    }

    public record Result(List<Violation> violations, List<RuleTiming> timings) {}

    public Result run(List<Rule> rules, int threads, Function<Rule, List<Violation>> evaluate) {
        CompletedRule[] completed = new CompletedRule[rules.size()];
        forEachRule(rules, threads,
                index -> completed[index] = check(rules.get(index), index + 1, rules.size(), evaluate));

        List<Violation> violations = new ArrayList<>();
        List<RuleTiming> timings = new ArrayList<>(completed.length);
        for (CompletedRule result : completed) {
            if (!result.violations().isEmpty()) {
                violations.addAll(result.violations());
            }
            timings.add(result.timing());
        }
        return new Result(violations, List.copyOf(timings));
    }

    public static void forEachRule(List<Rule> rules, int threads, IntConsumer runRule) {
        if (threads <= 1) {
            ParallelWork.forEach(rules.size(), threads, () -> runRule);
            return;
        }

        // Первое правило потока данных строит общую модель. Его потребители идут в той же
        // задаче, чтобы другие потоки могли проверять независимые правила, пока модель строится.
        int[] taskStarts = new int[rules.size()];
        int taskCount = 0;
        List<Integer> flowRules = new ArrayList<>();
        for (int index = 0; index < rules.size(); index++) {
            if (rules.get(index) instanceof AbstractFlowRule) {
                flowRules.add(index);
                if (flowRules.size() > 1) {
                    continue;
                }
            }
            taskStarts[taskCount++] = index;
        }

        ParallelWork.forEachCancellable(taskCount, threads, cancelled -> task -> {
            int first = taskStarts[task];
            if (flowRules.isEmpty() || first != flowRules.getFirst()) {
                runRule.accept(first);
                return;
            }
            for (int index : flowRules) {
                if (cancelled.getAsBoolean()) {
                    return;
                }
                ParallelWork.checkInterrupted();
                runRule.accept(index);
            }
        });
    }

    public CompletedRule check(Rule rule, int number, int total, Function<Rule, List<Violation>> evaluate) {
        progress.onRuleStarted(number, total, rule);
        long startBytes = allocations == null ? -1L : allocations.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        long elapsed;
        long allocated;
        List<Violation> issues;
        IndexProfile profile = new IndexProfile(allocations);
        try (profile) {
            issues = evaluate.apply(rule);
        } catch (RuntimeException | StackOverflowError failure) {
            throw new RuleFailedException(rule, failure);
        } finally {
            elapsed = System.nanoTime() - start;
            allocated = startBytes < 0 ? -1L : Math.max(-1L, allocations.getCurrentThreadAllocatedBytes() - startBytes);
            progress.onRuleFinished(number, total, rule, elapsed);
        }
        return new CompletedRule(issues, new RuleTiming(rule.code(), rule.name(), elapsed, allocated, profile.snapshot()));
    }

    public record CompletedRule(List<Violation> violations, RuleTiming timing) {}
}

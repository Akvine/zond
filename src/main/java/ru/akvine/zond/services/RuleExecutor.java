package ru.akvine.zond.services;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import ru.akvine.zond.concurrent.ParallelWork;
import ru.akvine.zond.models.RuleTiming;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.Rule;

/** Распределяет правила между потоками, сохраняя порядок каталога в результате и замерах. */
public final class RuleExecutor {
    private final ScanProgressListener progress;

    public RuleExecutor(ScanProgressListener progress) {
        this.progress = progress;
    }

    public record Result(List<Violation> violations, List<RuleTiming> timings) {}

    public Result run(List<Rule> rules, int threads, Function<Rule, List<Violation>> evaluate) {
        CompletedRule[] completed = new CompletedRule[rules.size()];
        ParallelWork.forEach(
                rules.size(),
                threads,
                () -> index -> completed[index] = check(rules.get(index), index + 1, rules.size(), evaluate));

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

    public CompletedRule check(Rule rule, int number, int total, Function<Rule, List<Violation>> evaluate) {
        progress.onRuleStarted(number, total, rule);
        long start = System.nanoTime();
        long elapsed;
        List<Violation> issues;
        try {
            issues = evaluate.apply(rule);
        } catch (RuntimeException | StackOverflowError failure) {
            throw new RuleFailedException(rule, failure);
        } finally {
            elapsed = System.nanoTime() - start;
            progress.onRuleFinished(number, total, rule, elapsed);
        }
        return new CompletedRule(issues, new RuleTiming(rule.code(), rule.name(), elapsed));
    }

    public record CompletedRule(List<Violation> violations, RuleTiming timing) {}
}

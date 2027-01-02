package ru.akvine.zond.services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ru.akvine.zond.models.RuleTiming;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.codesmell.UnusedClassRule;
import ru.akvine.zond.rules.codesmell.UnusedMethodRule;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;
import ru.akvine.zond.rules.logical.DivisionByZeroRule;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;
import ru.akvine.zond.rules.logical.TransactionOnPrivateMethodRule;
import ru.akvine.zond.rules.security.AuthorizationHeaderLoggingRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class RuleExecutorTest {
    private final Rule first = new AlwaysNullDereferenceRule();
    private final Rule second = new PossibleNullDereferenceRule();
    private final Rule independent = new TransactionOnPrivateMethodRule();
    private final Rule third = new DivisionByZeroRule();
    private final List<Rule> rules = List.of(first, second, independent, third);

    @Test
    @Timeout(10)
    public void independentRuleRunsWhileTheFlowModelIsBuiltAndResultsKeepCatalogOrder() {
        CountDownLatch building = new CountDownLatch(1);
        CountDownLatch independentFinished = new CountDownLatch(1);
        List<Rule> started = new CopyOnWriteArrayList<>();
        List<Rule> finished = new CopyOnWriteArrayList<>();
        RuleExecutor executor = new RuleExecutor(new ScanProgressListener() {
            @Override
            public void onRuleStarted(int number, int total, Rule rule) {
                assertThat(total).isEqualTo(rules.size());
                assertThat(rules.get(number - 1)).isSameAs(rule);
                started.add(rule);
            }

            @Override
            public void onRuleFinished(int number, int total, Rule rule, long nanos) {
                assertThat(total).isEqualTo(rules.size());
                assertThat(rules.get(number - 1)).isSameAs(rule);
                finished.add(rule);
                if (rule == independent) {
                    independentFinished.countDown();
                }
            }
        });

        RuleExecutor.Result result = executor.run(rules, 2, rule -> {
            // Первая проверка ждёт независимую. При выдаче соседних правил двум потокам
            // второе правило вошло бы в обработчик до окончания первой проверки.
            if (rule == first) {
                building.countDown();
                await(independentFinished);
            } else if (rule == independent) {
                await(building);
            } else {
                assertThat(finished).contains(first);
            }
            return List.of(new Violation(rule.errorLevel(), rule.errorType(), rule.code(),
                    rule.name(), Path.of("Example.java"), 1, "finding"));
        });

        assertThat(started).containsExactlyInAnyOrderElementsOf(rules);
        assertThat(finished).containsExactly(independent, first, second, third);
        List<String> codes = rules.stream().map(Rule::code).toList();
        assertThat(result.violations()).extracting(Violation::ruleCode).containsExactlyElementsOf(codes);
        assertThat(result.timings()).extracting(RuleTiming::code).containsExactlyElementsOf(codes);
    }

    @Test
    public void queuesFileChecksBeforeOtherGraphConsumersAndSharesExpensiveIndexes() {
        List<Rule> selected = List.of(new UnusedClassRule(), new SensitiveDataLoggingRule(), second,
                independent, new UnusedMethodRule(), first, new AuthorizationHeaderLoggingRule());
        assertThat(RuleWorkPlan.schedule(selected)).containsExactly(
                List.of(2, 5), List.of(3), List.of(0, 4), List.of(1, 6));
        RuleExecutor executor = new RuleExecutor((number, total, rule) -> {});
        RuleExecutor.Result result = executor.run(selected, 3, rule -> List.of());
        assertThat(result.timings()).extracting(RuleTiming::code).containsExactlyElementsOf(
                selected.stream().map(Rule::code).toList());
        assertThat(RuleWorkPlan.schedule(List.of())).isEmpty();
    }

    @Test
    public void sequentialScanKeepsTheOriginalOrderEvenForNonAdjacentFlowRules() {
        List<Rule> started = new ArrayList<>();
        RuleExecutor executor = new RuleExecutor((number, total, rule) -> started.add(rule));
        executor.run(rules, 1, rule -> List.of());
        assertThat(started).containsExactlyElementsOf(rules);
    }

    @Test
    public void selectedFlowRulesUseOneTaskAndStopAtTheFailingRule() {
        Thread caller = Thread.currentThread();
        List<Rule> started = new CopyOnWriteArrayList<>();
        RuleExecutor executor = new RuleExecutor((number, total, rule) -> started.add(rule));
        IllegalArgumentException failure = new IllegalArgumentException("broken input");
        assertThatThrownBy(() -> executor.run(List.of(second, third, first), 4, rule -> {
            assertThat(Thread.currentThread()).isSameAs(caller);
            if (rule == third) {
                throw failure;
            }
            return List.of();
        })).isInstanceOf(RuleFailedException.class).hasCause(failure).hasMessageContaining(third.code());
        assertThat(started).containsExactly(second, third);
    }

    @Test
    @Timeout(10)
    public void failureOfAnIndependentRuleStopsTheGroupEvenIfTheFirstRuleClearsItsInterrupt() {
        CountDownLatch building = new CountDownLatch(1);
        CountDownLatch blocked = new CountDownLatch(1);
        List<Rule> started = new CopyOnWriteArrayList<>();
        RuleExecutor executor = new RuleExecutor((number, total, rule) -> started.add(rule));
        IllegalArgumentException failure = new IllegalArgumentException("broken input");
        assertThatThrownBy(() -> executor.run(rules, 2, rule -> {
            if (rule == first) {
                building.countDown();
                try {
                    blocked.await();
                } catch (InterruptedException ignored) {
                    // Сторонний обработчик вернулся, сбросив флаг прерывания.
                }
            } else if (rule == independent) {
                await(building);
                throw failure;
            }
            return List.of();
        })).isInstanceOf(RuleFailedException.class).hasCause(failure);
        assertThat(started).containsExactlyInAnyOrder(first, independent);
    }

    @Test
    public void interruptionStopsTheRemainingRulesInTheSameTask() {
        List<Rule> started = new CopyOnWriteArrayList<>();
        RuleExecutor executor = new RuleExecutor((number, total, rule) -> started.add(rule));
        try {
            assertThatThrownBy(() -> executor.run(List.of(second, third), 2, rule -> {
                Thread.currentThread().interrupt();
                return List.of();
            })).isInstanceOf(IllegalStateException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(started).containsExactly(second);
        } finally {
            Thread.interrupted();
        }
    }

    public static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}

package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.AtomicUpdateSideEffectRule;
import ru.akvine.zond.rules.concurrency.IgnoredAcquisitionResultRule;
import ru.akvine.zond.rules.concurrency.InvalidSchedulePeriodRule;
import ru.akvine.zond.rules.concurrency.PeriodicTaskWithoutCatchRule;
import ru.akvine.zond.rules.concurrency.ReleaseWithoutAcquisitionRule;
import ru.akvine.zond.rules.concurrency.UncheckedLatchDeadlineRule;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class AtomicGatePrecisionTest {
    private static final String METHOD = """
            import java.util.concurrent.*;
            import java.util.concurrent.atomic.*;
            import java.util.concurrent.locks.*;
            class Dispatch {
                private final AtomicInteger events = new AtomicInteger();
                private int attempts;
                public int record(int value) { events.incrementAndGet(); return value + 1; }
                public void run(AtomicInteger count, ReentrantLock lock, Semaphore limit, CountDownLatch ready,
                                ScheduledExecutorService scheduler, Runnable work) throws Exception {
                    %s
                }
            }
            """;

    @Test
    public void conflictRepeatsTheFunctionOnJdk() throws Exception {
        AtomicInteger counter = new AtomicInteger();
        AtomicInteger sideEffects = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> updated = worker.submit(() -> counter.updateAndGet(value -> {
                if (sideEffects.incrementAndGet() == 1) {
                    entered.countDown();
                    try {
                        if (!proceed.await(5, TimeUnit.SECONDS)) {
                            throw new AssertionError("Нет обновления из второго потока");
                        }
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(stopped);
                    }
                }
                return value + 1;
            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            counter.incrementAndGet();
            proceed.countDown();
            assertThat(updated.get(5, TimeUnit.SECONDS)).isEqualTo(2);
            assertThat(sideEffects.get()).isGreaterThan(1);
        } finally {
            proceed.countDown();
            worker.shutdownNow();
            assertThat(worker.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"count.getAndUpdate(v -> { events.incrementAndGet(); return v+1; });",
            "count.updateAndGet(this::record);", "count.getAndAccumulate(1, (a,b) -> { attempts++; return a+b; });",
            "count.accumulateAndGet(1,(a,b) -> { this.attempts = a; return a+b; });",
            "count.updateAndGet(n -> { events.set(n); return n+1; });"})
    public void retryableUpdateWritesToAFieldOrCapturedState(String body) {
        assertThat(scan(new AtomicUpdateSideEffectRule(), body)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"count.updateAndGet(n -> n+1); events.incrementAndGet();",
            "count.updateAndGet(n -> { int local=n; local++; return local; });",
            "count.updateAndGet(n -> { AtomicInteger local = new AtomicInteger(n); return local.incrementAndGet(); });",
            "count.accumulateAndGet(1, Integer::sum);",
            "count.updateAndGet(n -> { if (false) { events.incrementAndGet(); } return n; });"})
    public void localTemporaryAndPureFunctionsCanBeRepeated(String body) {
        assertThat(scan(new AtomicUpdateSideEffectRule(), body)).isEmpty();
    }

    @Test
    public void releasesOnlyAfterASuccessfulAcquisition() {
        IgnoredAcquisitionResultRule attempt = new IgnoredAcquisitionResultRule();
        String unchecked = "lock.tryLock(); try { work.run(); } finally { lock.unlock(); }";
        assertThat(scan(attempt, unchecked)).hasSize(1);
        assertThat(scan(attempt, unchecked.replace("lock.tryLock();", "if (!lock.tryLock()) { return; }"))).isEmpty();
        assertThat(scan(attempt, unchecked.replace("try {", "if (!lock.isHeldByCurrentThread()){return;} try {")))
                .isEmpty();
        assertThat(scan(attempt, "Semaphore other=limit; other.tryAcquire(); work.run(); limit.release();")).hasSize(1);
        assertThat(scan(attempt, "limit.tryAcquire(); work.run(); lock.unlock();")).isEmpty();
        assertThat(scan(attempt, "RateLimiter budget = getLimiter(); budget.tryAcquire(); work.run(); budget.release();"))
                .isEmpty();
    }

    @Test
    public void interruptDuringAcquireMustNotIncreaseAvailablePermits() {
        Semaphore permits = new Semaphore(1);
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(permits::acquire).isInstanceOf(InterruptedException.class);
            assertThat(permits.availablePermits()).isOne();
        } finally {
            Thread.interrupted();
        }
        ReleaseWithoutAcquisitionRule release = new ReleaseWithoutAcquisitionRule();
        assertThat(scan(release, "try { limit.acquire(); work.run(); } finally { limit.release(); }")).hasSize(1);
        assertThat(scan(release, "try { lock.lockInterruptibly(); work.run(); } finally { lock.unlock(); }")).hasSize(1);
        assertThat(scan(release, "try { if (!limit.tryAcquire()){return;} work.run(); } finally { limit.release(); }"))
                .hasSize(1);
        assertThat(scan(release, "limit.acquire(); try { work.run(); } finally { limit.release(); }")).isEmpty();
        assertThat(scan(release, "boolean held=false; try { limit.acquire(); held=true; work.run(); }"
                + " finally { if (held) { limit.release(); } }")).isEmpty();
        assertThat(scan(release, "try { limit.acquireUninterruptibly(); work.run(); } finally { limit.release(); }"))
                .isEmpty();
    }

    @Test
    public void distinguishesAGateFromABestEffortWait() {
        UncheckedLatchDeadlineRule rule = new UncheckedLatchDeadlineRule();
        String wait = "ready.await(5, TimeUnit.SECONDS);";
        assertThat(scan(rule, wait + " markReady();")).hasSize(1);
        assertThat(scan(rule, wait + " logStatus();")).isEmpty();
        assertThat(scan(rule, wait + " if (ready.getCount()!=0) {return;} markReady();")).isEmpty();
        assertThat(scan(rule, "if (!ready.await(5, TimeUnit.SECONDS)) {return;} markReady();")).isEmpty();
        assertThat(scan(rule, "CountDownLatch done=new CountDownLatch(0); done.await(1, TimeUnit.SECONDS); markReady();"))
                .isEmpty();
    }

    @Test
    public void distinguishesInitialDelayFromPeriodAndEmptyWork() {
        String invalid = "scheduler.scheduleAtFixedRate(work, -1, 0, TimeUnit.SECONDS);";
        InvalidSchedulePeriodRule period = new InvalidSchedulePeriodRule();
        assertThat(scan(period, invalid)).hasSize(1);
        assertThat(scan(period, invalid.replace(", 0,", ", 1,"))).isEmpty();
        assertThat(scan(period, invalid.replace(", 0,", ", delay(),"))).isEmpty();
        PeriodicTaskWithoutCatchRule failures = new PeriodicTaskWithoutCatchRule();
        String empty = "scheduler.scheduleAtFixedRate(() -> {}, 0, 1, TimeUnit.SECONDS);";
        assertThat(RuleTests.lines(failures, METHOD.formatted(empty))).isEmpty();
        assertThat(RuleTests.lines(failures, METHOD.formatted(empty.replace("{}", "{ work.run(); }")))).hasSize(1);
        assertThat(RuleTests.lines(failures, METHOD.formatted(invalid.replace("work,", "() -> work.run(),")))).isEmpty();
    }

    private List<Violation> scan(EnterpriseRule rule, String body) {
        return rule.checkContext(sample(METHOD.formatted(body)));
    }
}

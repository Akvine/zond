package ru.akvine.zond.services;

import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.ContextIndexes;
import ru.akvine.zond.models.IndexProfile;
import ru.akvine.zond.models.RuleTiming;
import ru.akvine.zond.models.SourceIndexes;
import ru.akvine.zond.printers.IndexProfileSheets;
import ru.akvine.zond.rules.resources.TransactionalHttpCallRule;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class IndexProfilePrecisionTest {
    @Test
    public void nestedBuildTimesAreExclusiveAndCacheHitsDoNotRebuild() {
        ContextIndexes cache = new ContextIndexes();
        RuleExecutor executor = new RuleExecutor((number, total, rule) -> {}, true);
        RuleTiming timing = executor.check(new TransactionalHttpCallRule(), 1, 1, rule -> {
            String result = cache.module(String.class, () -> cache.project(Integer.class, () -> 7).toString());
            assertThat(cache.module(String.class, () -> "changed")).isSameAs(result);
            return List.of();
        }).timing();
        assertThat(timing.indexes()).extracting(IndexProfile.Timing::name).containsExactly("Integer", "String");
        assertThat(timing.indexes()).allSatisfy(index -> assertThat(index.builds()).isEqualTo(1));
        assertThat(timing.indexNanos()).isPositive();
        assertThat(timing.ownNanos() + timing.indexNanos() + timing.waitingNanos()).isEqualTo(timing.nanos());
        assertThat(timing.ownBytes()).isLessThanOrEqualTo(timing.allocatedBytes());
        assertThat(executor.check(new TransactionalHttpCallRule(), 1, 1, rule -> {
            cache.module(String.class, () -> "no");
            return List.of();
        }).timing().indexes()).isEmpty();
    }

    @Test
    public void otherWorkerWaitsWithoutPayingTheBuildCostTwice() throws Exception {
        SourceIndexes.Slot<String> slot = new SourceIndexes.Slot<>();
        AtomicInteger builds = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> waiter = new AtomicReference<>();
        try (java.util.concurrent.ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<List<IndexProfile.Timing>> first = pool.submit(() -> {
                try (IndexProfile profile = new IndexProfile(null)) {
                    slot.get("Graph", () -> {
                        started.countDown();
                        builds.incrementAndGet();
                        try {
                            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                        return "ready";
                    });
                    return profile.snapshot();
                }
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            Future<List<IndexProfile.Timing>> second = pool.submit(() -> {
                try (IndexProfile profile = new IndexProfile(null)) {
                    waiter.set(Thread.currentThread());
                    assertThat(slot.get("Graph", () -> "unexpected")).isEqualTo("ready");
                    return profile.snapshot();
                }
            });
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while ((waiter.get() == null || waiter.get().getState() != Thread.State.BLOCKED)
                        && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
            } finally {
                release.countDown();
            }
            assertThat(builds.get()).isEqualTo(1);
            assertThat(first.get()).singleElement().satisfies(index -> assertThat(index.builds()).isEqualTo(1));
            assertThat(second.get()).singleElement().satisfies(index -> {
                assertThat(index.builds()).isZero();
                assertThat(index.nanos()).isZero();
                assertThat(index.waitingNanos()).isPositive();
            });
        }
    }

    @Test
    public void failedBuilderDoesNotPublishPartialData() {
        ContextIndexes context = new ContextIndexes();
        assertThatThrownBy(() -> context.module(String.class, () -> context.module(String.class, () -> "loop")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(context.module(String.class, () -> "success")).isEqualTo("success");
    }

    @Test
    public void spreadsheetKeepsTotalsAndSeparateProfiles() throws IOException {
        RuleTiming rule = new RuleTiming("jr:57", "test", 15_000_000L, 4_194_304L,
                List.of(new IndexProfile.Timing("CallGraph", 1, 8_000_000L, 2_000_000L, 1_048_576L)));
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            IndexProfileSheets.write(workbook, List.of(rule));
            assertThat(workbook.getSheet("Профиль правил").getRow(1).getCell(3).getNumericCellValue()).isEqualTo(5.0);
            assertThat(workbook.getSheet("Профиль правил").getRow(1).getCell(7).getNumericCellValue()).isEqualTo(3.0);
            assertThat(workbook.getSheet("Общие индексы").getRow(1).getCell(1).getStringCellValue()).isEqualTo("CallGraph");
        }
    }
}

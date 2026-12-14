package ru.akvine.zond.concurrent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ParallelWorkTest {
    @Test
    @Timeout(10)
    public void failureCancelsOutstandingWorkEvenWhenTheHandlerClearsItsInterrupt() {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch blocked = new CountDownLatch(1);
        AtomicInteger completed = new AtomicInteger();
        IllegalArgumentException failure = new IllegalArgumentException("broken input");

        assertThatThrownBy(() -> ParallelWork.forEach(100, 2, () -> index -> {
            try {
                if (index == 0) {
                    started.countDown();
                    blocked.await();
                } else if (index == 1) {
                    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                    throw failure;
                }
            } catch (InterruptedException ignored) {
                // Обработчик библиотеки мог сбросить interrupt и вернуть управление.
            }
            completed.incrementAndGet();
        })).isSameAs(failure);
        assertThat(completed).hasValue(1);
    }

    @Test
    public void interruptedCallerDoesNotRunMoreItems() {
        try {
            assertThatThrownBy(() -> ParallelWork.forEach(3, 1, () -> index -> Thread.currentThread().interrupt()))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }
}

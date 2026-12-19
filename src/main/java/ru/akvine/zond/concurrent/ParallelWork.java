package ru.akvine.zond.concurrent;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/** Один обработчик на поток. Результаты записываются по индексу, очередь на каждый элемент не нужна. */
public final class ParallelWork {
    private ParallelWork() {
    }

    public static void forEach(int count, int threads, Supplier<IntConsumer> workerFactory) {
        forEachCancellable(count, threads, cancelled -> workerFactory.get());
    }

    /** Для составных задач позволяет проверять отмену между шагами, даже если библиотека сбросила interrupt. */
    public static void forEachCancellable(
            int count, int threads, Function<BooleanSupplier, IntConsumer> workerFactory) {
        if (count == 0) {
            return;
        }
        int workers = Math.min(count, Math.max(1, threads));
        if (workers == 1) {
            IntConsumer worker = workerFactory.apply(() -> false);
            for (int index = 0; index < count; index++) {
                checkInterrupted();
                worker.accept(index);
            }
            return;
        }

        AtomicInteger next = new AtomicInteger();
        try (ExecutorService pool = Executors.newFixedThreadPool(workers)) {
            ExecutorCompletionService<Void> tasks = new ExecutorCompletionService<>(pool);
            try {
                for (int worker = 0; worker < workers; worker++) {
                    tasks.submit(() -> {
                        IntConsumer action = workerFactory.apply(pool::isShutdown);
                        while (!pool.isShutdown()) {
                            checkInterrupted();
                            int index = next.getAndIncrement();
                            if (index >= count) {
                                break;
                            }
                            action.accept(index);
                        }
                        return null;
                    });
                }
                // Ошибка становится видна сразу, даже если первое задание ещё работает.
                for (int worker = 0; worker < workers; worker++) {
                    tasks.take().get();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Сканирование прервано", interrupted);
            } catch (ExecutionException failed) {
                if (failed.getCause() instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (failed.getCause() instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException("Ошибка параллельной обработки", failed.getCause());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    public static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("Сканирование прервано");
        }
    }
}

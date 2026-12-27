package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class ExecutorContracts {
    private ExecutorContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(774, """
                        import java.util.concurrent.*;
                        class Dispatcher {
                            private final ExecutorService pool = new ThreadPoolExecutor(1, 2, 1, TimeUnit.MINUTES,
                                    new ArrayBlockingQueue<>(8), new ThreadPoolExecutor.DiscardPolicy());
                            public Future<Integer> submit() {
                                return pool.submit(() -> 7);
                            }
                        }
                        """,
                        "DiscardPolicy", "AbortPolicy"),
                change(775, """
                        import java.util.concurrent.*;
                        class Dispatcher {
                            public ExecutorService create() {
                                ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 2, 1, TimeUnit.MINUTES,
                                        new SynchronousQueue<>(), new ThreadPoolExecutor.DiscardOldestPolicy());
                                return pool;
                            }
                        }
                        """,
                        "DiscardOldestPolicy", "AbortPolicy"),
                change(776, """
                        import java.util.concurrent.*;
                        class Worker {
                            public Future<?> finish(ExecutorService pool, Runnable job) {
                                pool.shutdown();
                                return pool.submit(job);
                            }
                        }
                        """,
                        "pool.shutdown();", "if (pool.isShutdown()) { throw new RejectedExecutionException(); }"),
                change(777, """
                        import java.util.concurrent.*;
                        class Dispatcher {
                            public ExecutorService create() {
                                ThreadPoolExecutor pool = new ThreadPoolExecutor(4, 2, 1, TimeUnit.MINUTES,
                                        new ArrayBlockingQueue<>(8), new ThreadPoolExecutor.AbortPolicy());
                                return pool;
                            }
                        }
                        """,
                        "(4, 2, 1,", "(1, 2, 1,"),
                change(778, """
                        import java.util.concurrent.*;
                        class Dashboard {
                            public Integer read(CompletableFuture<Integer> pending) {
                                if (pending.isDone()) {
                                    return pending.resultNow();
                                }
                                return null;
                            }
                        }
                        """,
                        "pending.isDone()", "pending.state() == Future.State.SUCCESS"),
                change(779, """
                        import java.util.concurrent.*;
                        class Request {
                            public String load(Callable<String> loader) throws Exception {
                                try (StructuredTaskScope.ShutdownOnFailure group = new StructuredTaskScope.ShutdownOnFailure()) {
                                    StructuredTaskScope.Subtask<String> task = group.fork(loader);
                                    group.join();
                                    return task.get();
                                }
                            }
                        }
                        """,
                        "group.join();", "group.join().throwIfFailed();"),
                change(780, """
                        import java.util.concurrent.atomic.*;
                        class Counter {
                            public void add(AtomicInteger counter, AtomicInteger writes) {
                                counter.updateAndGet(n -> {
                                    writes.incrementAndGet();
                                    return n + 1;
                                });
                            }
                        }
                        """,
                        """
                        counter.updateAndGet(n -> {
                                    writes.incrementAndGet();
                                    return n + 1;
                                });
                        """,
                        """
                        counter.updateAndGet(n -> n + 1);
                                writes.incrementAndGet();
                        """),
                change(781, """
                        import java.util.concurrent.locks.*;
                        class Lease {
                            public void run(Lock mutex, Runnable work) {
                                mutex.tryLock();
                                try { work.run(); } finally { mutex.unlock(); }
                            }
                        }
                        """,
                        "mutex.tryLock();", "if (!mutex.tryLock()) { return; }"),
                change(782, """
                        import java.util.concurrent.*;
                        class Batch {
                            public boolean finish(CountDownLatch ready) throws InterruptedException {
                                ready.await(3, TimeUnit.SECONDS);
                                return true;
                            }
                        }
                        """,
                        "ready.await(3, TimeUnit.SECONDS);", "if (!ready.await(3, TimeUnit.SECONDS)) { return false; }"),
                change(783, """
                        import java.util.concurrent.*;
                        class Permits {
                            public void run(Semaphore permits, Runnable action) throws InterruptedException {
                                try {
                                    permits.acquire();
                                    action.run();
                                } finally {
                                    permits.release();
                                }
                            }
                        }
                        """,
                        """
                        try {
                                    permits.acquire();
                        """,
                        """
                        permits.acquire();
                                try {
                        """),
                change(784, """
                        import java.util.concurrent.*;
                        class Repeater {
                            public ScheduledFuture<?> launch(ScheduledExecutorService scheduler, Runnable work) {
                                return scheduler.scheduleWithFixedDelay(work, 0, 0, TimeUnit.SECONDS);
                            }
                        }
                        """,
                        "work, 0, 0", "work, 0, 1"));
    }
}

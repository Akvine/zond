package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.concurrency.AtomicGetThenSetRule;
import ru.akvine.zond.rules.concurrency.SplitAtomicUpdateRule;
import ru.akvine.zond.rules.concurrency.SplitConcurrentMapActionRule;
import ru.akvine.zond.rules.concurrency.UnorderedSharedAccessRule;
import ru.akvine.zond.rules.concurrency.UnsafeTaskPublicationRule;

public class TaskInterleavingsPrecisionTest {
    private final Rule race = new UnorderedSharedAccessRule();
    private final Rule split = new SplitAtomicUpdateRule();
    private final Rule publication = new UnsafeTaskPublicationRule();

    @Test
    public void objectEscapesThroughCarrierButReplacingItsReferenceDetachesIt() {
        String source = """
                class Box { int value; }
                class Holder { Box box; }
                class Work {
                    public void run(Executor pool) {
                        Holder holder = new Holder();
                        Box local = new Box();
                        holder.box = local;
                        pool.execute(() -> holder.box.value = 42);
                        consume(local.value);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).containsExactly(9);
        assertThat(RuleTests.lines(race, source.replace("holder.box = local;", "holder.box = new Box();"))).isEmpty();
        assertThat(RuleTests.lines(race, source.replace("pool.execute", "holder.box = new Box(); pool.execute")))
                .isEmpty();
    }

    @Test
    public void simultaneousTasksCanReachTheSameObjectViaAParameterAndAReturn() {
        String source = """
                class Box { int value; }
                class Work {
                    public Box view(Box box) { return box; }
                    public void run(Executor pool, Box box) {
                        Box alias = view(box);
                        pool.execute(() -> alias.value = 1);
                        consume(box.value);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).containsExactly(7);
        assertThat(RuleTests.lines(race, source.replace("return box;", "return new Box();"))).isEmpty();
    }

    @Test
    public void boundMethodReferenceCapturesItsReceiver() {
        String source = """
                class Box {
                    int value;
                    public void write() { value = 2; }
                }
                class Work {
                    public void run(Executor pool, Box first, Box second) {
                        pool.execute(first::write);
                        consume(first.value);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).containsExactly(8);
        assertThat(RuleTests.lines(race, source.replace("first::write", "second::write"))).isEmpty();
    }

    @Test
    public void releaseAcquireOrdersOnlyThePathThatObservedTheFlag() {
        String source = """
                class Work {
                    int payload;
                    AtomicBoolean ready = new AtomicBoolean();
                    public void run(Executor pool) {
                        pool.execute(() -> { payload = 7; ready.setRelease(true); });
                        boolean seen = ready.getAcquire();
                        if (!seen) { return; }
                        consume(payload);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).isEmpty();
        assertThat(RuleTests.lines(publication, source)).isEmpty();
        assertThat(RuleTests.lines(publication, source.replace("getAcquire", "getOpaque"))).containsExactly(6);
        assertThat(RuleTests.lines(publication, source.replace("setRelease", "setPlain"))).containsExactly(6);
        assertThat(RuleTests.lines(race, source.replace("!seen", "seen"))).containsExactly(8);
    }

    @Test
    public void spinningOnAVolatileFlagNeedsAnObservedTrueValue() {
        String source = """
                class Work {
                    int payload;
                    volatile boolean ready;
                    public void run(Executor pool) {
                        pool.execute(() -> { payload = 7; ready = true; });
                        while (!ready) { Thread.onSpinWait(); }
                        consume(payload);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).isEmpty();
        assertThat(RuleTests.lines(publication, source.replace("volatile ", ""))).containsExactly(6);
        assertThat(RuleTests.lines(race, source.replace("Thread.onSpinWait();", "break;"))).containsExactly(7);
        assertThat(RuleTests.lines(race, source.replace("!ready", "ready == false"))).isEmpty();
        assertThat(RuleTests.lines(race, source.replace("payload = 7; ready = true;", "ready = true; payload = 7;")))
                .containsExactly(7);
    }

    @Test
    public void semaphoreCannotProvideOrderingIfAPermitAlreadyExisted() {
        String source = """
                class Work {
                    int value;
                    public void run(Executor pool) throws Exception {
                        Semaphore signal = new Semaphore(0);
                        pool.execute(() -> { value = 42; signal.release(); });
                        signal.acquire();
                        consume(value);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).isEmpty();
        assertThat(RuleTests.lines(race, source.replace("Semaphore(0)", "Semaphore(1)"))).containsExactly(7);
        assertThat(RuleTests.lines(race, source.replace("signal.acquire()", "signal.tryAcquire()"))).containsExactly(7);
        assertThat(RuleTests.lines(race, source.replace("signal.acquire();", "if (signal.tryAcquire()) {")
                .replace("consume(value);", "consume(value); }"))).isEmpty();
    }

    @Test
    public void timedLatchWaitOrdersOnlyTheSuccessPath() {
        String source = """
                class Work {
                    int value;
                    public void run(Executor pool) throws Exception {
                        CountDownLatch signal = new CountDownLatch(1);
                        pool.execute(() -> { value = 42; signal.countDown(); });
                        if (signal.await(1, TimeUnit.SECONDS)) {
                            consume(value);
                        } else {
                            consume(value);
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).containsExactly(9);
        assertThat(RuleTests.lines(race, source.replace("if (signal", "if (!signal"))).containsExactly(7);
    }

    @Test
    public void readWriteLockViewsExcludeAWriterButTwoReadersCanOverlap() {
        String source = """
                class Work {
                    int value;
                    final ReadWriteLock rw = new ReentrantReadWriteLock();
                    public void run(Executor pool) {
                        Lock writer = rw.writeLock();
                        pool.execute(() -> {
                            writer.lock();
                            try { value = 1; } finally { writer.unlock(); }
                        });
                        rw.readLock().lock();
                        try { consume(value); } finally { rw.readLock().unlock(); }
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).isEmpty();
        assertThat(RuleTests.lines(race, source.replace("writeLock()", "readLock()"))).containsExactly(11);
    }

    @Test
    public void aSuccessfulTryLockAndReentrantAcquisitionsProtectTheCriticalSection() {
        String source = """
                class Work {
                    int value;
                    Lock lock;
                    public void run(Executor pool) {
                        pool.execute(() -> {
                            lock.lock();
                            lock.lock();
                            lock.unlock();
                            try { value = 1; } finally { lock.unlock(); }
                        });
                        if (!lock.tryLock()) { return; }
                        try { consume(value); } finally { lock.unlock(); }
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).isEmpty();
        assertThat(RuleTests.lines(race, source.replace("!lock.tryLock()", "lock.tryLock()")))
                .containsExactly(12);
        assertThat(RuleTests.lines(race, source.replace("lock.unlock();", "lock.unlock(); lock.unlock();")))
                .containsExactly(12);
    }

    @Test
    public void twoSynchronizedSectionsDoNotProtectAReadModifyWrite() {
        String source = """
                class Work {
                    int count;
                    final Object monitor = new Object();
                    public void run(Executor pool) {
                        pool.execute(() -> { synchronized (monitor) { count++; } });
                        int old;
                        synchronized (monitor) { old = count; }
                        int next = old + 1;
                        synchronized (monitor) { count = next; }
                    }
                }
                """;
        assertThat(RuleTests.lines(split, source)).containsExactly(9);
        String continuous = source.replace("old = count; }", "old = count;")
                .replace("synchronized (monitor) { count = next;", "count = next;");
        assertThat(RuleTests.lines(split, continuous)).isEmpty();
    }

    @Test
    public void twoChecksAndWritesAreNotCompareAndSet() {
        String source = """
                class Work {
                    AtomicBoolean started = new AtomicBoolean();
                    public void run(Executor pool) {
                        pool.execute(() -> { if (!started.get()) { started.set(true); } });
                        if (!started.get()) { started.set(true); }
                    }
                }
                """;
        assertThat(RuleTests.lines(split, source)).containsExactly(5);
        assertThat(RuleTests.lines(split, source.replace("if (!started.get()) { started.set(true); }",
                "started.compareAndSet(false, true);"))).isEmpty();
    }

    @Test
    public void atomicArrayOperationsOnlyConflictOnTheSameSlot() {
        String source = """
                class Work {
                    AtomicIntegerArray counts = new AtomicIntegerArray(2);
                    public void run(Executor pool) {
                        pool.execute(() -> counts.incrementAndGet(0));
                        int old = counts.get(0);
                        counts.set(0, old + 1);
                    }
                }
                """;
        assertThat(RuleTests.lines(split, source)).containsExactly(6);
        assertThat(RuleTests.lines(split, source.replace("incrementAndGet(0)", "incrementAndGet(1)"))).isEmpty();
        assertThat(RuleTests.lines(split, source.replace("counts.set(0, old + 1)", "counts.incrementAndGet(0)")))
                .isEmpty();
    }

    @Test
    public void threadLocalAccessInTheWorkerDiffersFromCapturingTheParentValue() {
        String source = """
                class Box { int count; }
                class Work {
                    final ThreadLocal<Box> current = ThreadLocal.withInitial(Box::new);
                    public void run(Executor pool) {
                        Box captured = current.get();
                        pool.execute(() -> current.get().count = 1);
                        consume(captured.count);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).isEmpty();
        assertThat(RuleTests.lines(race, source.replace("current.get().count", "captured.count"))).containsExactly(7);
        assertThat(RuleTests.lines(race, source.replace("Box::new", "() -> new Box()"))).isEmpty();
    }

    @Test
    public void threadLocalCanContainTheSameObjectInSeveralThreads() {
        String source = """
                class Box { int value; }
                class Work {
                    final Box shared = new Box();
                    final ThreadLocal<Box> current = ThreadLocal.withInitial(() -> shared);
                    public void run(Executor pool) {
                        pool.execute(() -> { Box box = current.get(); box.value = 42; });
                        Box box = current.get();
                        consume(box.value);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).containsExactly(8);
        assertThat(RuleTests.lines(race, source.replace("() -> shared", "Box::new"))).isEmpty();
        String explicit = source.replace("() -> shared", "Box::new")
                .replace("Box box = current.get();", "current.set(shared); Box box = current.get();");
        assertThat(RuleTests.lines(race, explicit)).containsExactly(8);
        assertThat(RuleTests.lines(race, explicit.replace("current.set(shared);", "current.set(shared); current.remove();")))
                .isEmpty();
    }

    @Test
    public void constructorAndArrayCellsTransferTheSameObjectToTheWorker() {
        String source = """
                class Box { int value; }
                class Message {
                    final Box payload;
                    public Message(Box payload) { this.payload = payload; }
                }
                class Work {
                    public void run(Executor pool, Box box, Box other) {
                        Message message = new Message(box);
                        Box[] captured = {box, other};
                        pool.execute(() -> message.payload.value = 42);
                        consume(captured[0].value);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).containsExactly(11);
        assertThat(RuleTests.lines(race, source.replace("new Message(box)", "new Message(other)"))).isEmpty();
        assertThat(RuleTests.lines(race, source.replace("captured[0]", "captured[1]"))).isEmpty();
    }

    @Test
    public void directThreadLocalDereferenceTracksTheSupplierAndRemoval() {
        String source = """
                class Box { int value; }
                class Work {
                    final Box shared = new Box();
                    final ThreadLocal<Box> current = ThreadLocal.withInitial(() -> shared);
                    public void run(Executor pool) {
                        Box previous = current.get();
                        pool.execute(() -> previous.value = 1);
                        current.remove();
                        consume(current.get().value);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).containsExactly(9);
        String fresh = source.replace("() -> shared", "Box::new");
        assertThat(RuleTests.lines(race, fresh)).isEmpty();
        assertThat(RuleTests.lines(race, fresh.replace("current.remove();", ""))).containsExactly(9);
    }

    @Test
    public void aFlagAlreadyTrueOrObservedWithTheWrongPolarityDoesNotPublishPayload() {
        String source = """
                class Work {
                    int payload;
                    volatile boolean ready;
                    public void run(Executor pool) {
                        pool.execute(() -> { payload = 7; ready = true; });
                        boolean missing = !ready;
                        if (!missing) { consume(payload); }
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).isEmpty();
        assertThat(RuleTests.lines(race, source.replace("if (!missing)", "if (missing)"))).containsExactly(7);
        assertThat(RuleTests.lines(race, source.replace("boolean ready;", "boolean ready = true;"))).containsExactly(7);
    }

    @Test
    public void waitingOnAFutureOnlyOrdersNormalCompletion() {
        String source = """
                class Work {
                    int state;
                    public void run(ExecutorService pool) throws Exception {
                        Future<?> done = pool.submit(() -> state = 42);
                        try {
                            done.get(1, TimeUnit.SECONDS);
                            consume(state);
                        } catch (Exception ex) { log(ex); }
                        consume(state);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).containsExactly(9);
        assertThat(RuleTests.lines(race, source.replace("log(ex);", "throw ex;"))).isEmpty();
        assertThat(RuleTests.lines(race, source.replace("get(1, TimeUnit.SECONDS)", "get()"))).containsExactly(9);
    }

    @Test
    public void virtualAndPlatformThreadBuildersPublishOnlyAfterJoin() {
        String source = """
                class Work {
                    int state;
                    public void run() throws Exception {
                        Thread worker = Thread.ofVirtual().name("reader").start(() -> state = 2);
                        consume(state);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).containsExactly(5);
        assertThat(RuleTests.lines(race, source.replace("ofVirtual", "ofPlatform"))).containsExactly(5);
        assertThat(RuleTests.lines(race, source.replace("consume(state);", "worker.join(); consume(state);")))
                .isEmpty();
    }

    @Test
    public void directExecutorRunsWorkOnTheCallerThread() {
        String source = """
                class Work {
                    int state;
                    public void run() {
                        Executor executor = Runnable::run;
                        executor.execute(() -> state = 1);
                        consume(state);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).isEmpty();
        assertThat(RuleTests.lines(race, source.replace("Runnable::run", "task -> task.run()"))).isEmpty();
        assertThat(RuleTests.lines(race, source.replace("Runnable::run", "Executors.newCachedThreadPool()")))
                .containsExactly(6);
    }

    @Test
    public void aFreshAtomicOnlyEscapesIfAnAliasIsShared() {
        Rule atomic = new AtomicGetThenSetRule();
        String source = """
                class Work {
                    public void run(Executor pool) {
                        AtomicInteger counter = new AtomicInteger();
                        AtomicInteger alias = counter;
                        int old = counter.getAcquire();
                        alias.setRelease(old + 1);
                    }
                }
                """;
        assertThat(RuleTests.lines(atomic, source)).isEmpty();
        assertThat(RuleTests.lines(atomic, source.replace("int old", "pool.execute(() -> alias.incrementAndGet()); int old")))
                .containsExactly(6);
    }

    @Test
    public void protectingOnlyTheWriteDoesNotProtectTheEarlierRead() {
        Rule atomic = new AtomicGetThenSetRule();
        String source = """
                class Work {
                    AtomicInteger counter;
                    public void run() {
                        int old = counter.get();
                        synchronized (this) { counter.set(old + 1); }
                    }
                }
                """;
        assertThat(RuleTests.lines(atomic, source)).containsExactly(5);
        assertThat(RuleTests.lines(atomic, source.replace("public void", "public synchronized void"))).isEmpty();

        Rule map = new SplitConcurrentMapActionRule();
        String lookup = """
                class Work {
                    ConcurrentMap<String,String> values;
                    public void run(String key) {
                        String old = values.get(key);
                        if (old == null) { synchronized (this) { values.put(key, "missing"); } }
                    }
                }
                """;
        assertThat(RuleTests.lines(map, lookup)).containsExactly(5);
        assertThat(RuleTests.lines(map, lookup.replace("public void", "public synchronized void"))).isEmpty();
    }
}

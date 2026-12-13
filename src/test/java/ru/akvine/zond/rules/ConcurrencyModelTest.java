package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.concurrency.*;

import static org.assertj.core.api.Assertions.assertThat;

class ConcurrencyModelTest {
    private final Rule race = new UnorderedSharedAccessRule();
    private final Rule split = new SplitAtomicUpdateRule();
    private final Rule publish = new UnsafeTaskPublicationRule();

    @Test
    void capturedObjectAliasAndThreadEscape() {
        assertThat(RuleTests.lines(race, """
                class A {
                    class Box { int n; }
                    void bad(ExecutorService pool) {
                        Box box = new Box(); Box other = box;
                        pool.execute(() -> box.n=1);
                        pool.execute(() -> consume(other.n));
                    }
                    void safe(ExecutorService pool) {
                        pool.execute(() -> { Box b=new Box(); b.n=1; });
                        pool.execute(() -> { Box b=new Box(); consume(b.n); });
                    }
                    void slots() {
                        int[] a = new int[2];
                        new Thread(() -> a[0]=1).start();
                        consume(a[1]);
                    }
                }
                """)).containsExactly(6);
    }

    @Test
    void parentChildAndTwoWorkers() {
        assertThat(RuleTests.lines(race, """
                class A {
                    int n;
                    void a() throws Exception {
                        Thread t=new Thread(() -> n=1);
                        n=2; t.start();
                        consume(n);
                        t.join(); consume(n);
                    }
                    void b(ExecutorService pool) throws Exception {
                        Future<?> f=pool.submit(() -> n=1);
                        f.get(); pool.submit(() -> consume(n));
                    }
                    void c() throws Exception {
                        var pool=Executors.newSingleThreadExecutor();
                        pool.execute(() -> n=1);
                        pool.execute(() -> consume(n));
                    }
                    void d() {
                        CompletableFuture.runAsync(() -> n=1).thenRunAsync(() -> consume(n)).join();
                        consume(n);
                    }
                    void e() throws Exception {
                        var latch = new CountDownLatch(1);
                        Thread.startVirtualThread(() -> { n=1; latch.countDown(); });
                        latch.await(); consume(n);
                    }
                }
                """)).containsExactly(6);
    }

    @Test
    void locksetsAndMethodReferences() {
        assertThat(RuleTests.lines(race, """
                class A {
                    int n;
                    Object a, b;
                    Lock mutex;
                    synchronized void update() { n=1; }
                    void safe() {
                        new Thread(this::update).start();
                        synchronized (this) { consume(n); }
                    }
                    void withLock() {
                        new Thread(() -> {mutex.lock();try { n=1; } finally {mutex.unlock();}}).start();
                        mutex.lock(); try { consume(n); } finally {mutex.unlock();}
                    }
                    void different() {
                        new Thread(() -> { synchronized (a) { n=1; } }).start();
                        synchronized (b) { consume(n); }
                    }
                }
                """)).containsExactly(16);
    }

    @Test
    void visibilityDoesNotImplyAtomicity() {
        assertThat(RuleTests.lines(split, """
                class A {
                    volatile int n;
                    AtomicInteger value;
                    void bad() {
                        new Thread(() -> n++).start();
                        n+=1;
                    }
                    void badAtomic() {
                        new Thread(() -> value.set(value.get()+1)).start();
                        int old=value.get();
                        value.set(old+1);
                    }
                    void safe() {
                        new Thread(() -> value.incrementAndGet()).start();
                        value.incrementAndGet();
                    }
                    void safe2() {
                        new Thread(() -> { synchronized(this) { n++; } }).start();
                        synchronized(this) { n++; }
                    }
                }
                """)).containsExactly(6,11);
    }

    @Test
    void publicationNeedsReleaseAndAcquireInTheRightOrder() {
        String code = """
                class A {
                    int payload;
                    boolean ready;
                    void run() {
                        new Thread(() -> { payload=42; ready=true; }).start();
                        if(ready) consume(payload);
                    }
                }
                """;
        String safe = code.replace("boolean ready", "volatile boolean ready");
        assertThat(RuleTests.lines(publish,code)).containsExactly(6);
        assertThat(RuleTests.lines(race,code)).isEmpty();
        assertThat(RuleTests.lines(publish,safe)).isEmpty();
        assertThat(RuleTests.lines(race,safe)).isEmpty();
        assertThat(RuleTests.lines(race,safe.replace("payload=42; ready=true;", "ready=true; payload=42;")))
                .containsExactly(6);
    }

    @Test
    void proxyTasksShareCapturedArgumentsButDirectCallsAreOrdered() {
        String code = """
                class Box { int n; }
                @Service class Jobs {
                    @Async public CompletableFuture<Integer> update(Box b) {
                        b.n=1;
                        return CompletableFuture.completedFuture(1);
                    }
                    void direct(Box b){ update(b); consume(b.n); }
                }
                class Client {
                    void overlap(Jobs jobs, Box x) {
                        jobs.update(x);
                        consume(x.n);
                    }
                    void ordered(Jobs jobs, Box x) {
                        jobs.update(x).join();
                        consume(x.n);
                    }
                }
                """;
        assertThat(RuleTests.lines(race,code)).containsExactly(12);
    }

    @Test
    void exclusiveLaunchesAndSnapshots() {
        String code = """
                class A {
                    int n;
                    void one(boolean flag) {
                        if(flag) new Thread(() -> n=42).start();
                        else new Thread(() -> n=24).start();
                    }
                    void copy() {
                        int old=n;
                        new Thread(() -> n=42).start();
                        consume(old);
                    }
                    void update() {
                        new Thread(() -> { int v=n; n=v+1; }).start();
                        int v=n;
                        n=v+2;
                    }
                }
                """;
        assertThat(RuleTests.lines(race,code)).isEmpty();
        assertThat(RuleTests.lines(split,code)).containsExactly(15);
    }

    @Test
    void volatileFlagOnCapturedObject() {
        String code = """
                class Box { int value; volatile boolean ready; }
                class Client {
                    void run(Box box){
                        new Thread(() -> {box.value=1;box.ready=true;}).start();
                        if(box.ready) consume(box.value);
                    }
                }
                """;
        assertThat(RuleTests.lines(race,code)).isEmpty();
        assertThat(RuleTests.lines(publish,code)).isEmpty();
        assertThat(RuleTests.lines(publish,code.replace("volatile ",""))).containsExactly(5);
    }
}

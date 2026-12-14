package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.concurrency.*;

import static org.assertj.core.api.Assertions.assertThat;

class ConcurrencyModelTest {
    private final Rule race = new UnorderedSharedAccessRule();
    private final Rule split = new SplitAtomicUpdateRule();
    private final Rule publish = new UnsafeTaskPublicationRule();

    @Test public void sharedPredicateAndConditionalBarrier() {
        String source = """
                class Runner {
                    int n;
                    void run(ExecutorService pool, boolean flag) throws Exception {
                        Future<?> f=pool.submit(() -> { if(flag) n=1; });
                        if(flag) { use(n); }
                    }
                }
                """;
        assertThat(RuleTests.lines(race,source)).containsExactly(5);
        assertThat(RuleTests.lines(race,source.replace("if(flag) { use", "if(!flag) { use"))).isEmpty();
        assertThat(RuleTests.lines(race,source.replace("use(n);","f.get(); use(n);"))).isEmpty();
        assertThat(RuleTests.lines(race,source.replace("if(flag) n","n").replace("{ use(n); }","f.get(); use(n);")))
                .containsExactly(5);
    }

    @Test public void atomicFlagPublicationModes() {
        String source = """
                class Runner {
                    int n; final AtomicBoolean ready=new AtomicBoolean();
                    void run(ExecutorService pool) {
                        pool.execute(() -> { n=1; ready.setRelease(true); });
                        if(ready.getAcquire()) use(n);
                    }
                }
                """;
        assertThat(RuleTests.lines(publish,source)).isEmpty();
        assertThat(RuleTests.lines(race,source)).isEmpty();
        assertThat(RuleTests.lines(publish,source.replace("getAcquire","getOpaque"))).containsExactly(5);
        assertThat(RuleTests.lines(publish,source.replace("setRelease","setPlain"))).containsExactly(5);
        assertThat(RuleTests.lines(race,source.replace("n=1; ready.setRelease(true);","ready.setRelease(true); n=1;")))
                .containsExactly(5);
    }

    @Test public void structuredScopeJoinsChildren() {
        String source = """
                class Runner {
                    int n;
                    void run() throws Exception {
                        try (var scope = new StructuredTaskScope<>()) {
                            var sub = scope.fork(() -> { n=1; return 42; });
                            use(n);
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(race,source)).containsExactly(6);
        assertThat(RuleTests.lines(race,source.replace("use(n);","scope.join(); use(n);"))).isEmpty();
    }

    @Test public void freshObjectsArePrivateUnlessCaptured() {
        String source = """
                class Runner {
                    class Box { int n; }
                    void fill() { Box b=new Box(); b.n=1; }
                    void run(ExecutorService pool) {
                        pool.execute(this::fill);
                        pool.execute(this::fill);
                    }
                }
                """;
        assertThat(RuleTests.lines(race,source)).isEmpty();
        assertThat(RuleTests.lines(race,source.replace("void fill() { Box b=new Box();","Box b=new Box(); void fill() {")))
                .containsExactly(3);
    }

    @Test public void repeatedWorkerAllocatesFreshResourceInFactory() {
        String source = """
                class Scope implements AutoCloseable {
                    long bytes;
                    void finish() { bytes=1; }
                    public void close() {}
                }
                class Factory {
                    final Scope shared=new Scope();
                    Scope open() { Scope value=new Scope(); return value; }
                }
                class Runner {
                    void use(Scope scope) { scope.finish(); }
                    void start(ExecutorService pool,Factory factory) {
                        Runnable worker=()->{ try(Scope scope=factory.open()){ use(scope); } };
                        pool.execute(worker);
                        pool.execute(worker);
                    }
                }
                """;
        assertThat(RuleTests.lines(race,source)).isEmpty();
        assertThat(RuleTests.lines(race,source.replace("return value;", "return shared;"))).containsExactly(3);
    }

    @Test public void rejectedSubmissionAndItsFallbackCannotBothRun() {
        String source = """
                class Runner {
                    int count;
                    void run(ExecutorService pool) {
                        try { pool.execute(() -> count++); }
                        catch (RejectedExecutionException failure) { count++; }
                    }
                }
                """;
        assertThat(RuleTests.lines(split,source)).isEmpty();
        assertThat(RuleTests.lines(split,source.replace("count++); }","count++); pool.execute(() -> {}); }")))
                .containsExactly(5);
        assertThat(RuleTests.lines(split,source.replace("catch (RejectedExecutionException failure)", "finally")))
                .containsExactly(5);
    }

    @Test
    public void nestedHelpersTransferObjectsAndDoNotOrderReassignedFutures() {
        String source = """
                class Runner {
                    class Box { int value; }
                    void write(Box b) { b.value=1; }
                    void launch(ExecutorService pool, Box box) throws Exception {
                        Future<?> f=pool.submit(() -> write(box));
                        f=pool.submit(() -> {});
                        f.get();
                        use(box.value);
                    }
                }
                """;
        assertThat(RuleTests.lines(race,source)).containsExactly(8);
        assertThat(RuleTests.lines(race,source.replace("f=pool.submit(() -> {});",""))).isEmpty();
    }

    @Test
    public void nestedWorkersOutliveParentUnlessJoined() {
        String source = """
                class A {
                    int n;
                    void run(ExecutorService first, ExecutorService other) throws Exception {
                        Future<?> outer=first.submit(() -> {
                            other.submit(() -> n=1);
                        });
                        outer.get();
                        consume(n);
                    }
                }
                """;
        assertThat(RuleTests.lines(race,source)).containsExactly(8);
        assertThat(RuleTests.lines(race,source.replace("other.submit(() -> n=1);",
                "CompletableFuture.runAsync(() -> n=1,other).join();"))).isEmpty();
    }

    @Test
    public void completionBarriersAndLateStages() {
        String source = """
                class A {
                    int n, m;
                    void run() {
                        var a=CompletableFuture.runAsync(() -> n=1);
                        var b=CompletableFuture.runAsync(() -> m=1);
                        CompletableFuture.allOf(a,b).join();
                        consume(n);
                        consume(m);
                    }
                }
                """;
        assertThat(RuleTests.lines(race,source)).isEmpty();
        assertThat(RuleTests.lines(race,source.replace(".join()", ""))).containsExactly(7,8);
        assertThat(RuleTests.lines(race,source.replace("allOf(a,b)", "allOf(a)"))).containsExactly(8);
        assertThat(RuleTests.lines(race, """
                class A {
                    int n;
                    void run() {
                        CompletableFuture.supplyAsync(() -> 1)
                                .thenCompose(i -> CompletableFuture.runAsync(() -> n=i))
                                .thenRun(() -> consume(n)).join();
                        consume(n);
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void allLatchSignalsAndSharedSingleWorker() {
        String source = """
                class A {
                    int n, m;
                    void run(ExecutorService pool) throws Exception {
                        var done = new CountDownLatch(2);
                        pool.execute(() -> { n=1; done.countDown(); });
                        pool.execute(() -> { m=1; done.countDown(); });
                        done.await();
                        consume(n);
                        consume(m);
                    }
                    void serial() {
                        var one=Executors.newFixedThreadPool(1);
                        CompletableFuture.runAsync(() -> n=1, one);
                        CompletableFuture.runAsync(() -> consume(n), one);
                    }
                }
                """;
        assertThat(RuleTests.lines(race,source)).isEmpty();
        assertThat(RuleTests.lines(race,source.replace("Latch(2)", "Latch(1)"))).containsExactly(8,9);
    }

    @Test
    public void capturedObjectAliasAndThreadEscape() {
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
    public void parentChildAndTwoWorkers() {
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
    public void locksetsAndMethodReferences() {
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
    public void visibilityDoesNotImplyAtomicity() {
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
    public void publicationNeedsReleaseAndAcquireInTheRightOrder() {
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
    public void proxyTasksShareCapturedArgumentsButDirectCallsAreOrdered() {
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
    public void exclusiveLaunchesAndSnapshots() {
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
    public void varHandlesAndPublication() {
        String code = """
                class Box { int value; boolean ready; }
                class Client {
                    final VarHandle flag=lookup.findVarHandle(Box.class,"ready",boolean.class);
                    void run(Box box){
                        new Thread(() -> {box.value=1;flag.setRelease(box,true);}).start();
                        if((boolean)flag.getAcquire(box)) consume(box.value);
                    }
                }
                """;
        assertThat(RuleTests.lines(race,code)).isEmpty();
        assertThat(RuleTests.lines(publish,code)).isEmpty();
        assertThat(RuleTests.lines(publish,code.replace("setRelease","setOpaque"))).containsExactly(6);
    }

    @Test
    public void crossClassTransfersAndLargeGraph() {
        String code = """
                class Box { int value; }
                class Writer { void set(Box box) { box.value=42; } }
                class Client {
                    Writer writer;
                    void run(Box box, ExecutorService pool) throws Exception {
                        Future<?> f=pool.submit(() -> writer.set(box));
                        consume(box.value);
                    }
                }
                """;
        assertThat(RuleTests.lines(race,code)).containsExactly(7);
        assertThat(RuleTests.lines(race,code.replace("consume(","f.get(); consume("))).isEmpty();
        assertThat(RuleTests.lines(race,code.replace("consume(box.value);","consume(box.value);".repeat(300)))).isNotEmpty();
    }

    @Test
    public void volatileFlagOnCapturedObject() {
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

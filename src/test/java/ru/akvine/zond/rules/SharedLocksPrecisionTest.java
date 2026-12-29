package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.concurrency.MutableStateInSingletonBeanRule;
import ru.akvine.zond.rules.concurrency.NonThreadSafeCollectionInBeanRule;
import ru.akvine.zond.rules.concurrency.ParallelStreamSideEffectRule;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

public class SharedLocksPrecisionTest {
    private static final String FIELDS = """
                private final Object guard = new Object();
                private final Object other = new Object();
                private final Lock mutex = new ReentrantLock();
                private final ReadWriteLock rw = new ReentrantReadWriteLock();
                private final Lock reader = rw.readLock();
                private final Lock writer = rw.writeLock();
                private final StampedLock stamped = new StampedLock();
            """;
    private static final String GLOBAL = """
                private final Map<Integer, Integer> cache = new HashMap<>();
                private int version;
            """;
    private static final String CHANGE = "cache.put(1, 2); version++;";
    private static final String READ = "cache.get(1); int current = version;";

    public record Case(String write, String read, boolean conflict) {
    }

    public static Stream<Case> locks() {
        String local = "Object alias = guard; synchronized (alias) { %s }";
        String fresh = "Object local = new Object(); synchronized (local) { %s }";
        String monitor = "synchronized (guard) { %s }";
        String stamp = "long s = stamped.writeLock(); try { %s } finally { stamped.unlockWrite(s); }";
        String stampedRead = "long s = stamped.readLock(); try { %s } finally { stamped.unlockRead(s); }";
        return Stream.of(
                new Case(monitor, monitor, false),
                new Case(monitor, local, false),
                new Case(local, "synchronized (this.guard) { %s }", false),
                new Case(local, "synchronized (other) { %s }", true),
                new Case(fresh, fresh, true),
                new Case(monitor, "%s", true),
                new Case("synchronized (this) { %s }", "synchronized (State.class) { %s }", true),
                new Case(locked("mutex"), locked("this.mutex"), false),
                new Case(locked("mutex"), "synchronized (mutex) { %s }", true),
                new Case(locked("rw.writeLock()"), locked("reader"), false),
                new Case(locked("rw.readLock()"), locked("writer"), true),
                new Case(locked("reader"), locked("reader"), true),
                new Case(locked("writer"), locked("mutex"), true),
                new Case(stamp, stampedRead, false),
                new Case(stampedRead, stampedRead, true),
                new Case(stamp, "long s = stamped.readLock(); stamped.unlockRead(s); %s", true),
                new Case("mutex.tryLock(); %s", locked("mutex"), true),
                new Case("if (mutex.tryLock()) { try { %s } finally { mutex.unlock(); } }",
                        locked("mutex"), false));
    }

    public static String locked(String name) {
        return name + ".lock(); try { %s } finally { " + name + ".unlock(); }";
    }

    @ParameterizedTest
    @MethodSource("locks")
    public void writersMustExcludeWritersAndReadersEvenInPrivateHelpers(Case example) {
        for (boolean delegate : List.of(true, false)) {
            String helpers = delegate ? "private void store() { " + CHANGE + " } private void inspect() { " + READ + " }" : "";
            String body = """
                    @Service class State {
                        %s
                        %s
                        public void write() { %s }
                        public void read() { %s }
                        %s
                    }
                    """.formatted(FIELDS, GLOBAL, example.write().formatted(delegate ? "store();" : CHANGE),
                    example.read().formatted(delegate ? "inspect();" : READ), helpers);
            for (Rule rule : List.of(new MutableStateInSingletonBeanRule(), new NonThreadSafeCollectionInBeanRule())) {
                assertThat(RuleTests.check(rule, body)).as("%s, delegate=%s", rule.code(), delegate)
                        .hasSize(example.conflict() ? 1 : 0);
            }
        }
    }

    @Test
    public void readLockDoesNotSerializeTwoUpdates() throws Exception {
        ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> holding = executor.submit(() -> {
                lock.readLock().lock();
                try {
                    acquired.countDown();
                    return release.await(10, TimeUnit.SECONDS);
                } finally {
                    lock.readLock().unlock();
                }
            });
            try {
                assertThat(acquired.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(lock.readLock().tryLock()).isTrue();
                lock.readLock().unlock();
                assertThat(lock.writeLock().tryLock()).isFalse();
            } finally {
                release.countDown();
            }
            assertThat(holding.get(5, TimeUnit.SECONDS)).isEqualTo(true);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"guard", "this", "State.class", "results"})
    public void aSharedMonitorMustBeAcquiredInsideTheParallelAction(String lock) {
        String code = """
                class State {
                    private final Object guard = new Object();
                    void update(List<Integer> ids) {
                        List<Integer> results = new ArrayList<>();
                        ids.parallelStream().forEach(n -> { synchronized (%s) { results.add(n); } });
                        ids.parallelStream().forEach(n -> { synchronized (new Object()) { results.add(n); } });
                        synchronized (%s) { ids.parallelStream().forEach(results::add); }
                    }
                }
                """.formatted(lock, lock);
        assertThat(RuleTests.lines(new ParallelStreamSideEffectRule(), code)).containsExactly(6, 7);
    }

    @Test
    public void readAndWriteViewsHaveDifferentSemanticsInWorkers() {
        String source = """
                class State {
                    private final ReadWriteLock rw = new ReentrantReadWriteLock();
                    void update(List<Integer> input) {
                        List<Integer> result = new ArrayList<>();
                        input.parallelStream().forEach(n -> { %s });
                        input.parallelStream().forEach(n -> { %s });
                    }
                }
                """.formatted(locked("rw.readLock()").formatted("result.add(n);"),
                locked("rw.writeLock()").formatted("result.add(n);"));
        assertThat(RuleTests.lines(new ParallelStreamSideEffectRule(), source)).containsExactly(5);
    }

    @Test
    public void monitorOfASynchronizedMethodDoesNotMoveToItsExecutor() {
        String source = """
                @Component class State {
                    private int revision;
                    private final Map<Integer, Integer> cache = new HashMap<>();
                    public synchronized void write(Executor pool) {
                        pool.execute(() -> { revision++; cache.clear(); });
                    }
                    public synchronized int read() { return revision + cache.size(); }
                }
                """;
        assertThat(RuleTests.lines(new MutableStateInSingletonBeanRule(), source)).containsExactly(2);
        assertThat(RuleTests.lines(new NonThreadSafeCollectionInBeanRule(), source)).containsExactly(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ALIAS.subList(1, 2).clear();", "ALIAS.reversed().removeFirst();",
            "List<Integer> alias = ALIAS; List<Integer> second = alias; second.replaceAll(x -> x + 1);",
            "Iterator<Integer> it = ALIAS.iterator(); it.next(); it.remove();",
            "List.of(8, 9).forEach(ALIAS::add);", "Collections.rotate(ALIAS, 1);", "Collections.fill(ALIAS, 7);"})
    public void mutableViewsAndIteratorKeepTheBackingCollectionButCopiesDoNot(String action) {
        String body = """
                import java.util.*;
                @Service class State {
                    private final List<Integer> items = new ArrayList<>(List.of(1, 2, 3));
                    public void change() { %s }
                }
                """;
        NonThreadSafeCollectionInBeanRule rule = new NonThreadSafeCollectionInBeanRule();
        assertThat(RuleTests.lines(rule, body.formatted(action.replace("ALIAS", "items")))).containsExactly(3);
        assertThat(RuleTests.lines(rule, body.formatted(action.replace("ALIAS", "new ArrayList<>(items)")))).isEmpty();
    }

    @Test
    public void jdkViewReallyChangesTheBackingCollection() {
        List<Integer> items = new ArrayList<>(List.of(1, 2, 3));
        List<Integer> copy = new ArrayList<>(items);
        items.reversed().subList(1, 3).clear();
        assertThat(items).containsExactly(3);
        assertThat(copy).containsExactly(1, 2, 3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"new Vector<>()", "new Stack<>()", "new CopyOnWriteArrayList<>()",
            "Collections.synchronizedList(new ArrayList<>())", "synchronizedList(new LinkedList<>())"})
    public void aliasesPreserveTheThreadSafeImplementation(String initializer) {
        String code = """
                import java.util.*;
                import java.util.concurrent.*;
                import static java.util.Collections.synchronizedList;
                class Jobs {
                    public void run(List<Integer> input) {
                        List<Integer> items = %s;
                        List<Integer> alias = items;
                        input.parallelStream().forEach(alias::add);
                        input.parallelStream().forEach(x -> { List<Integer> sink = items; sink.add(x); });
                        input.parallelStream().forEach(x -> { List<Integer> local = new ArrayList<>(); local.add(x); });
                    }
                }
                """;
        ParallelStreamSideEffectRule rule = new ParallelStreamSideEffectRule();
        assertThat(RuleTests.lines(rule, code.formatted(initializer))).isEmpty();
        assertThat(RuleTests.lines(rule, code.formatted("new ArrayList<>()"))).containsExactly(8, 9);
    }

    @Test
    public void concurrentFactoriesAndImmutableArithmeticAreNotUnsafeMutations() {
        String body = """
                import java.util.*;
                import java.util.concurrent.*;
                class Jobs {
                    public void run(List<Integer> input, BigDecimal balance) {
                        Set<Integer> a = ConcurrentHashMap.newKeySet();
                        Set<Integer> b = Collections.newSetFromMap(new ConcurrentHashMap<>());
                        Set<Integer> c = Collections.newSetFromMap(new HashMap<>());
                        Map<Integer, Integer> counts = new Hashtable<>();
                        StringBuffer buffer = new StringBuffer();
                        StringBuilder builder = new StringBuilder();
                        input.parallelStream().forEach(a::add);
                        input.parallelStream().forEach(b::add);
                        input.parallelStream().forEach(c::add);
                        input.parallelStream().forEach(n -> counts.merge(n, 1, Integer::sum));
                        input.parallelStream().forEach(n -> balance.add(BigDecimal.valueOf(n)));
                        input.parallelStream().forEach(buffer::append);
                        input.parallelStream().forEach(builder::append);
                    }
                }
                """;
        assertThat(RuleTests.lines(new ParallelStreamSideEffectRule(), body)).containsExactly(13, 17);
    }
}

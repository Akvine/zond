package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.logical.RepeatedWeakReferenceReadRule;
import ru.akvine.zond.rules.resources.CleanerCapturesReferentRule;
import ru.akvine.zond.rules.resources.ContextClassLoaderNotRestoredRule;
import ru.akvine.zond.rules.resources.DifferentListenerRemovalRule;
import ru.akvine.zond.rules.resources.GrowingSharedCollectionRule;
import ru.akvine.zond.rules.resources.SoftReferenceCacheRule;
import ru.akvine.zond.rules.resources.StaticListenerRetentionRule;
import ru.akvine.zond.rules.resources.WeakMapStrongValueRule;

import java.beans.PropertyChangeListener;
import java.beans.PropertyChangeSupport;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

public class MemoryContractPrecisionTest {
    private static final String WEAK = """
            import java.lang.ref.*;
            import java.util.*;
            import java.util.stream.Stream;
            class Catalogue {
                public record View(Object cached) {}
                public record Copy(Object original) {
                    public Copy { original = original.toString(); }
                }
                public static class Holder {
                    private Object key;
                    public Holder(Object value) { key = value; }
                }
                public static class Item { public void run() { } }
                private final Map<Item, Object> pool;
                public Catalogue() { pool = Collections.synchronizedMap(new WeakHashMap<>()); }
                public void put(Item key, Item other) {
                    Item alias = key;
                    %s
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"key", "alias", "new Holder(key)", "new View(alias)", "new Object[]{other, key}",
            "List.of(Optional.of(alias))", "Map.entry(alias, other)", "(Runnable) alias::run",
            "(Runnable) () -> key.run()", "Objects.requireNonNull(key)", "Stream.of(key).toList()",
            "key == null ? other : alias"})
    public void followsValuesToTheSameObject(String expression) {
        String body = "pool.put(key, " + expression + ");";
        assertThat(RuleTests.lines(new WeakMapStrongValueRule(), WEAK.formatted(body))).hasSize(1);
        assertThat(RuleTests.lines(new WeakMapStrongValueRule(), WEAK.formatted(body)
                .replace("new WeakHashMap", "new HashMap"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"new WeakReference<>(key)", "new View(new SoftReference<>(key))",
            "new Copy(key)", "(Runnable) other::run", "key.hashCode()", "new Item()", "other",
            "List.of(new WeakReference<>(alias))", "Stream.of(key).map(System::identityHashCode).toList()"})
    public void doesNotAssumeThatAnyConstructorKeepsItsArgument(String expression) {
        assertThat(RuleTests.lines(new WeakMapStrongValueRule(), WEAK.formatted("pool.put(key," + expression + ");")))
                .isEmpty();
    }

    @Test
    public void handlesComputedKeysAsValuesAndLocalCollectionChanges() {
        String program = WEAK.formatted("""
                pool.computeIfAbsent(key, id -> new View(id));
                pool.compute(key, (id, old) -> { return new WeakReference<>(id); });
                pool.computeIfAbsent(other, id -> (Runnable) id::run);
                List<Item> buffer = new ArrayList<>();
                buffer.add(key);
                pool.putIfAbsent(key, buffer);
                """);
        assertThat(RuleTests.lines(new WeakMapStrongValueRule(), program)).hasSize(3);
        assertThat(RuleTests.lines(new WeakMapStrongValueRule(), program.replace("buffer.add(key);",
                "buffer.add(key); buffer.clear();"))).hasSize(2);
    }

    @Test
    public void aliasMustReachTheSameDefinition() {
        String source = WEAK.formatted("key = other; pool.put(key, alias);");
        assertThat(RuleTests.lines(new WeakMapStrongValueRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new WeakMapStrongValueRule(), source.replace("key, alias", "key, key"))).hasSize(1);
    }

    @Test
    public void copiedArrayIsDifferentFromArrayStoredAsElement() {
        String[] parts = {"old"};
        List<String> copy = List.of(parts);
        List<Object> same = List.of((Object) parts);
        parts[0] = "changed";
        assertThat(copy).containsExactly("old");
        assertThat(same.getFirst()).isSameAs(parts);
        String code = """
                import java.util.*;
                class Cache {
                    public void remember(String[] parts, int[] numbers) {
                        WeakHashMap<Object, Object> cache = new WeakHashMap<>();
                        cache.put(parts, List.of(parts));
                        cache.put(parts, Set.of((Object) parts));
                        cache.put(numbers, List.of(numbers));
                        cache.put(parts, Optional.of(parts));
                    }
                }
                """;
        assertThat(RuleTests.lines(new WeakMapStrongValueRule(), code)).containsExactly(6, 7, 8);
    }

    @Test
    public void resolvesConstructorStorageAcrossProjectFiles() {
        String code = """
                import java.util.*;
                class Store {
                    public void add(WeakHashMap<Object, Object> items, Object key) {
                        items.put(key, new Box(key));
                    }
                }
                """;
        Map<String, String> files = Map.of("Box.java", "public record Box(Object value) {}", "Store.java", code);
        ScanContext context = new ScanContext(Path.of("."), RuleTests.project(files), List.of(), List.of());
        assertThat(new WeakMapStrongValueRule().checkContext(context)).hasSize(1);
    }

    private static final String CLEANUP = """
            import java.lang.ref.*;
            class Upload {
                private final Cleaner cleaner = Cleaner.create();
                private final Handle handle = new Handle();
                public static class Handle { public void close() {} }
                public final class Release implements Runnable {
                    @Override public void run() { close(); }
                }
                private void close() { handle.close(); }
                private static void sweep() {}
                public void register() {
                    Handle copy = handle;
                    Runnable cleanup = %s;
                    cleaner.register(this, cleanup);
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"this::close", "() -> close()", "() -> handle.close()", "() -> this.handle.close()",
            "() -> Upload.this.close()", "new Release()", "new Runnable() { public void run() { close(); } }"})
    public void cleanerCapturesTheOwner(String callback) {
        assertThat(RuleTests.lines(new CleanerCapturesReferentRule(), CLEANUP.formatted(callback))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"handle::close", "this.handle::close", "copy::close", "() -> copy.close()",
            "Upload::sweep", "() -> sweep()", "new Runnable() { public void run() { copy.close(); } }"})
    public void independentHandleIsEnough(String callback) {
        assertThat(RuleTests.lines(new CleanerCapturesReferentRule(), CLEANUP.formatted(callback))).isEmpty();
    }

    @Test
    public void eventPublisherRemovesOnlyTheMatchingSubscription() {
        AtomicInteger hits = new AtomicInteger();
        PropertyChangeSupport source = new PropertyChangeSupport(this);
        PropertyChangeListener subscription = event -> hits.incrementAndGet();
        source.addPropertyChangeListener("topic", subscription);
        source.removePropertyChangeListener("other", subscription);
        source.firePropertyChange("topic", 0, 1);
        assertThat(hits.get()).isEqualTo(1);
        source.removePropertyChangeListener("topic", subscription);
        assertThat(source.getPropertyChangeListeners()).isEmpty();
    }

    private static final String LISTENER = """
            import java.beans.*;
            class View {
                private static final PropertyChangeSupport BUS = new PropertyChangeSupport(View.class);
                private final PropertyChangeListener hook = this::refresh;
                private void refresh(PropertyChangeEvent event) {}
                public void start() { BUS.addPropertyChangeListener("topic", hook); }
                public void stop() { BUS.removePropertyChangeListener("topic", %s); }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"this::refresh", "e -> refresh(e)", "item -> { refresh(item); }"})
    public void freshCallbackCannotReplaceRegisteredInstance(String remove) {
        String code = LISTENER.formatted(remove);
        assertThat(RuleTests.lines(new DifferentListenerRemovalRule(), code)).containsExactly(7);
        assertThat(RuleTests.lines(new StaticListenerRetentionRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new DifferentListenerRemovalRule(), LISTENER.formatted("hook"))).isEmpty();
        assertThat(RuleTests.lines(new StaticListenerRetentionRule(), LISTENER.formatted("hook"))).isEmpty();
    }

    @Test
    public void publisherPropertyAndScopeControlReachability() {
        String wrong = LISTENER.formatted("hook").replace("removePropertyChangeListener(\"topic\"",
                "removePropertyChangeListener(\"other\"");
        assertThat(RuleTests.lines(new StaticListenerRetentionRule(), wrong)).containsExactly(6);
        assertThat(RuleTests.lines(new StaticListenerRetentionRule(), wrong.replace("static final", "final"))).isEmpty();
        assertThat(RuleTests.lines(new StaticListenerRetentionRule(), wrong.replace("class View", "@Service class View")))
                .isEmpty();
        assertThat(RuleTests.lines(new DifferentListenerRemovalRule(), wrong.replace("hook); }\n}",
                "this::refresh); }\n}"))).isEmpty();
    }

    @Test
    public void weakReferenceReadMayFailEvenAfterAnExplicitCheck() {
        WeakReference<String> ref = new WeakReference<>("name");
        String held = ref.get();
        ref.clear();
        assertThat(held).isEqualTo("name");
        assertThat(ref.get()).isNull();
        String code = """
                import java.lang.ref.*;
                import java.util.*;
                class Cache {
                    public void check(WeakReference<String> a, WeakReference<String> b) {
                        Reference<String> alias = a;
                        if (a.get() != null) { alias.get().length(); }
                        String saved = b.get();
                        if (saved != null) { saved.length(); b.get().length(); }
                        if (Objects.nonNull(b.get())) { a.get().length(); }
                        if (a.get() == null) { return; }
                        a.get().trim();
                    }
                }
                """;
        assertThat(RuleTests.lines(new RepeatedWeakReferenceReadRule(), code)).containsExactly(6, 8, 11);
        assertThat(RuleTests.lines(new RepeatedWeakReferenceReadRule(),
                code.replace("java.lang.ref", "java.util.concurrent.atomic")
                        .replace("WeakReference<", "Reference<").replace("Reference<", "AtomicReference<"))).isEmpty();
    }

    private static final String COLLECTION = """
            import java.util.*;
            import java.util.concurrent.*;
            class Journal {
                private static final Queue<String> data = new %s;
                public void accept(String value) {
                    Queue<String> buffer = data;
                    %s
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"ConcurrentLinkedQueue<>()", "LinkedBlockingQueue<>()", "LinkedList<>()",
            "ArrayDeque<>(80)", "PriorityBlockingQueue<>(80)"})
    public void initialCapacityDoesNotGuaranteeAnUpperBound(String type) {
        GrowingSharedCollectionRule rule = new GrowingSharedCollectionRule();
        assertThat(RuleTests.lines(rule, COLLECTION.formatted(type, "buffer.offer(value);"))).hasSize(1);
        assertThat(RuleTests.lines(rule, COLLECTION.formatted(type, "if (data.size() >= 80) { return; } buffer.offer(value);")))
                .isEmpty();
        assertThat(RuleTests.lines(rule, COLLECTION.formatted(type, "data.offer(value); buffer.poll();"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ArrayBlockingQueue<>(80)", "LinkedBlockingQueue<>(80)",
            "LinkedBlockingDeque<>(80)", "SynchronousQueue<>()"})
    public void knowsBoundedAndRendezvousQueues(String type) {
        assertThat(RuleTests.lines(new GrowingSharedCollectionRule(), COLLECTION.formatted(type, "data.offer(value);")))
                .isEmpty();
    }

    @Test
    public void classLoaderMustBeRestoredOnTheSameThreadAfterFailures() {
        String source = """
                class Handler {
                    public void execute(ClassLoader next, Thread other, Runnable task) {
                        Thread worker = Thread.currentThread();
                        ClassLoader previous = worker.getContextClassLoader();
                        worker.setContextClassLoader(next);
                        try { task.run(); } finally { %s }
                    }
                }
                """;
        ContextClassLoaderNotRestoredRule rule = new ContextClassLoaderNotRestoredRule();
        assertThat(RuleTests.lines(rule, source.formatted("Thread.currentThread().setContextClassLoader(previous);")))
                .isEmpty();
        assertThat(RuleTests.lines(rule, source.formatted("other.setContextClassLoader(previous);"))).containsExactly(5);
        assertThat(RuleTests.lines(rule, source.formatted("task.run(); worker.setContextClassLoader(previous);")))
                .containsExactly(5);
        assertThat(RuleTests.lines(rule, source.formatted("").replace("worker.setContextClassLoader(next)",
                "other.setContextClassLoader(next)"))).isEmpty();
    }

    @Test
    public void distinguishesSpringPolicyFromCapacityAndLocalCopies() {
        String code = """
                import java.util.*;
                import org.springframework.util.ConcurrentReferenceHashMap;
                import org.springframework.util.ConcurrentReferenceHashMap.ReferenceType;
                class Table {
                    private final int WEAK_CAPACITY = 16;
                    private final ReferenceType policy = ReferenceType.WEAK;
                    private final Map<String,String> a = new ConcurrentReferenceHashMap<>(WEAK_CAPACITY);
                    private final Map<String,String> b = new ConcurrentReferenceHashMap<>(16, policy);
                    private final Map<String,String> c = new ConcurrentReferenceHashMap<>(16, ReferenceType.SOFT);
                    public void demo(ReferenceType mode) {
                        Map<String, String> local;
                        local = new ConcurrentReferenceHashMap<>();
                    }
                }
                """;
        assertThat(RuleTests.lines(new SoftReferenceCacheRule(), code)).containsExactly(7, 9);
        assertThat(RuleTests.lines(new SoftReferenceCacheRule(), code.replace("org.springframework.util", "sample")))
                .isEmpty();
    }

    @Test
    public void avoidsLibrariesWithMatchingNames() {
        String code = """
                import local.SoftReference;
                import local.WeakHashMap;
                import local.Cleaner;
                class UserIndex {
                    private SoftReference<Object> state;
                    public void demo(WeakHashMap<Object, Object> pool, Object key, Cleaner cleaner) {
                        pool.put(key, key);
                        cleaner.register(this, this::close);
                        Builder.newBuilder().softValues();
                    }
                    private void close() {}
                }
                """;
        assertThat(RuleTests.lines(new WeakMapStrongValueRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new CleanerCapturesReferentRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new SoftReferenceCacheRule(), code)).isEmpty();
    }
}

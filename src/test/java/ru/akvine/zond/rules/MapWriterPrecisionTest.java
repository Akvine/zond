package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.CheckThenActRule;
import ru.akvine.zond.rules.concurrency.SplitConcurrentMapActionRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class MapWriterPrecisionTest {
    private static final String CACHE = """
            import java.util.concurrent.*;
            import java.util.*;
            class Index {
                private final ConcurrentMap<String,Integer> entries = new ConcurrentHashMap<>();
                public void refresh(String key) {
                    Integer first = entries.get(key);
                    if (first != null) { return; }
                    int next = 3;
                    synchronized (entries) {
                        Integer current = entries.get(key);
                        if (current == null || current < next) {
                            entries.put(key, next);
                        }
                    }
                }
                public void update(String key) {
                    %s
                }
                %s
            }
            """;

    public RuleSettings paths() {
        return new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "entries.put(key, 9);",
            "this.entries.put(key, 9);",
            "Map<String,Integer> target=entries; target.put(key, 9);",
            "synchronized (this) { entries.put(key, 9); }",
            "entries.clear();",
            "entries.merge(key, 9, Integer::max);"
    })
    public void secondReadDoesNotProtectFromWritersUsingAnotherLock(String write) {
        SplitConcurrentMapActionRule rule = new SplitConcurrentMapActionRule();
        String source = CACHE.formatted(write, "");
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(issue -> {
            assertThat(issue.steps()).isEmpty();
            assertThat(issue.line()).isEqualTo(12);
            assertThat(issue.message()).contains("current", "update()", "строка 17");
        });
        rule.setSettings(paths());
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(issue -> {
            assertThat(issue.steps()).extracting(Violation.Step::line).containsExactly(10, 17, 12);
            assertThat(issue.steps()).extracting(Violation.Step::task).containsExactly(0, 1, 0);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "synchronized (entries) { entries.put(key, 9); }",
            "synchronized (this.entries) { updateInternal(key); }",
            "Map<String,Integer> alias = entries; synchronized (alias) { alias.put(key, 9); }",
            "if (false) { entries.put(key, 9); }"
    })
    public void aFreshCheckAndAllWritersUsingTheSameMonitorAreSafe(String write) {
        String helper = write.contains("updateInternal")
                ? "private void updateInternal(String key) { entries.put(key, 9); }" : "";
        assertThat(RuleTests.check(new SplitConcurrentMapActionRule(), CACHE.formatted(write, helper))).isEmpty();
    }

    @Test
    public void checksBothReadAndWriteLocksOfAnotherMethod() {
        String source = """
                import java.util.concurrent.*;
                import java.util.concurrent.locks.*;
                class Cache {
                    private final ConcurrentMap<String,Integer> entries=new ConcurrentHashMap<>();
                    private final ReadWriteLock rw = new ReentrantReadWriteLock();
                    private final Lock gate=rw.writeLock();
                    private final Lock other=rw.readLock();
                    public void compute(String id) {
                        gate.lock();
                        try {
                            if (!entries.containsKey(id)) { entries.put(id, 1); }
                        } finally { gate.unlock(); }
                    }
                    public void replace(String id) {
                        other.lock();
                        try { entries.put(id, 3); } finally { other.unlock(); }
                    }
                }
                """;
        CheckThenActRule rule = new CheckThenActRule();
        rule.setSettings(paths());
        assertThat(RuleTests.check(rule, source)).isEmpty();
        assertThat(RuleTests.check(rule, source.replace("rw.readLock()", "new ReentrantLock()")))
                .singleElement().satisfies(issue -> assertThat(issue.steps())
                        .extracting(Violation.Step::line).containsExactly(11, 16, 11));
    }

    @Test
    public void anotherKnownKeyDoesNotCompete() {
        String source = CACHE.formatted("entries.put(\"other\",9);", "").replace("get(key)", "get(\"fixed\")")
                .replace("put(key, next)", "put(\"fixed\", next)");
        assertThat(RuleTests.check(new SplitConcurrentMapActionRule(), source)).isEmpty();
    }

    @Test
    public void expiryCleanupMustNotRemoveEntriesRefreshedInTheMeantime() {
        String source = """
                class Cache {
                    ConcurrentMap<String,Entry> entries = new ConcurrentHashMap<>();
                    public Integer lookup(String key, long now) {
                        Entry snapshot = entries.get(key);
                        if (snapshot == null) { return null; }
                        if (snapshot.expiresAt < now) {
                            entries.remove(key);
                            return null;
                        }
                        return snapshot.value;
                    }
                }
                """;
        SplitConcurrentMapActionRule rule = new SplitConcurrentMapActionRule();
        assertThat(RuleTests.lines(rule, source)).containsExactly(7);
        assertThat(RuleTests.check(rule, source.replace("remove(key)", "remove(key, snapshot)"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"guard", "cache", "this"})
    public void requiresAContinuousLockEvenWhenTheCodeIsPrivate(String mutex) {
        String source = """
                import java.util.concurrent.*;
                class Cache {
                    private final ConcurrentMap<String,Integer> cache = new ConcurrentHashMap<>();
                    private final Object guard = new Object();
                    public void refresh(String k) { apply(k); }
                    private void apply(String k) {
                        Integer data;
                        synchronized (MUTEX) { data = cache.get(k); }
                        if (data == null) {
                            synchronized (MUTEX) { cache.put(k, 2); }
                        }
                    }
                    public void update(String k) { synchronized (MUTEX) { cache.put(k, 1); } }
                }
                """.replace("MUTEX", mutex);
        SplitConcurrentMapActionRule rule = new SplitConcurrentMapActionRule();
        assertThat(RuleTests.lines(rule, source)).containsExactly(10);
        String guarded = source.replace("apply(k);", "synchronized (" + mutex + ") { apply(k); }");
        assertThat(RuleTests.lines(rule, guarded)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"new ReentrantLock()", "new ReentrantReadWriteLock().writeLock()"})
    public void innerUnlockKeepsTheCallingMethodsHold(String initializer) {
        String code = """
                import java.util.concurrent.*;
                import java.util.concurrent.locks.*;
                class Cache {
                    private final ConcurrentMap<String,Integer> cache = new ConcurrentHashMap<>();
                    private final Lock gate = INITIAL;
                    public void refresh(String k) {
                        gate.lock();
                        try { apply(k); } finally { gate.unlock(); }
                    }
                    private void apply(String k) {
                        boolean missing;
                        gate.lock();
                        try { missing = !cache.containsKey(k); } finally { gate.unlock(); }
                        if (missing) {
                            gate.lock();
                            try { cache.put(k, 3); } finally { gate.unlock(); }
                        }
                    }
                    public void update(String k) {
                        gate.lock();
                        try { cache.put(k, 7); } finally { gate.unlock(); }
                    }
                }
                """.replace("INITIAL", initializer);
        SplitConcurrentMapActionRule rule = new SplitConcurrentMapActionRule();
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        String gap = code.replace("gate.lock();\n        try { apply(k); } finally { gate.unlock(); }", "apply(k);");
        assertThat(RuleTests.lines(rule, gap)).containsExactly(15);
    }

    @Test
    public void reassignmentBreaksTheDependenceOnTheRead() {
        String code = """
                import java.util.concurrent.*;
                class Cache {
                    private final ConcurrentMap<String,Integer> cache = new ConcurrentHashMap<>();
                    public void update(String key, Integer other) {
                        Integer saved;
                        saved = cache.get(key);
                        saved = other;
                        if (saved == null) { cache.put(key, 1); }
                    }
                }
                """;
        SplitConcurrentMapActionRule rule = new SplitConcurrentMapActionRule();
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("saved = other;", ""))).containsExactly(8);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Integer fresh = entries.get(id); if (fresh != null) { return; }",
            "boolean missing = !entries.containsKey(id); if (!missing) { return; }",
            "Integer fresh; fresh = entries.get(id); if (Objects.nonNull(fresh)) { return; }"
    })
    public void reportsOnlyTheReadDrivingTheWriteAfterAnEarlyReturn(String recheck) {
        String code = """
                import java.util.*;
                import java.util.concurrent.*;
                class Cache {
                    private final ConcurrentMap<String,Integer> entries = new ConcurrentHashMap<>();
                    public void insert(String id) {
                        Integer old = entries.get(id);
                        if (old == null) {
                            synchronized (entries) {
                                RECHECK
                                entries.put(id, 1);
                            }
                        }
                    }
                    public void replace(String id) { synchronized (entries) { entries.put(id, 2); } }
                }
                """.replace("RECHECK", recheck);
        SplitConcurrentMapActionRule rule = new SplitConcurrentMapActionRule();
        rule.setSettings(paths());
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        String unsafe = code.replace("synchronized (entries) { entries.put(id, 2); }", "entries.put(id, 2);");
        List<Violation> findings = RuleTests.check(rule, unsafe);
        assertThat(findings).singleElement().satisfies(finding -> {
            assertThat(finding.line()).isEqualTo(10);
            assertThat(finding.steps()).extracting(Violation.Step::line).containsExactly(9, 14, 10);
        });
    }

    @Test
    public void waitAndConditionReleaseAProtectingLock() {
        String code = """
                import java.util.concurrent.*;
                import java.util.concurrent.locks.*;
                class Cache {
                    private final ConcurrentMap<String,Integer> entries = new ConcurrentHashMap<>();
                    private final ReentrantLock lock = new ReentrantLock();
                    private final Condition change = lock.newCondition();
                    public void insert(String id) throws InterruptedException {
                        lock.lock();
                        try {
                            Integer data = entries.get(id);
                            if (data == null) {
                                change.await();
                                entries.put(id, 1);
                            }
                        } finally { lock.unlock(); }
                    }
                }
                """;
        SplitConcurrentMapActionRule rule = new SplitConcurrentMapActionRule();
        assertThat(RuleTests.lines(rule, code)).containsExactly(13);
        assertThat(RuleTests.lines(rule, code.replace("change.await();", ""))).isEmpty();
        String monitor = code.replace("lock.lock();", "").replace("try {", "synchronized (entries) {")
                .replace("finally { lock.unlock(); }", "").replace("change.await();", "entries.wait(50);");
        assertThat(RuleTests.lines(rule, monitor)).containsExactly(13);
        assertThat(RuleTests.lines(rule, monitor.replace("entries.wait(50);", ""))).isEmpty();
    }
}

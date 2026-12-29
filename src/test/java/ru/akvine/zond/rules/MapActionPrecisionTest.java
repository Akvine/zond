package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.concurrency.CheckThenActRule;
import ru.akvine.zond.rules.concurrency.SplitConcurrentMapActionRule;

import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

public class MapActionPrecisionTest {
    private static final String WORK = """
            import java.util.*;
            import java.util.concurrent.*;
            import java.util.concurrent.locks.*;
            class Index {
                private final ConcurrentMap<String,Integer> cache = new ConcurrentHashMap<>();
                private final Lock gate = new ReentrantLock();
                public void run(String key, String other, boolean enabled) {
                    Map<String,Integer> alias = cache;
                    String previous = key;
                    %s
                }
            }
            """;

    public record Case(String read, String condition, String action, String safe) {
        public String code(boolean saved, boolean race) {
            String statement = race ? action : safe;
            String value = saved ? "seen" : read;
            String type = read.contains("containsKey") ? "boolean" : "Integer";
            return WORK.formatted((saved ? type + " seen = " + read + "; " : "")
                    + "if (" + condition.replace("READ", value) + ") { " + statement + " }");
        }
    }

    public static Stream<Case> operations() {
        return Stream.of(
                new Case("cache.containsKey(key)", "!READ", "cache.put(key, 1);", "cache.putIfAbsent(key, 1);"),
                new Case("cache.containsKey(key)", "READ", "alias.remove(previous);", "alias.remove(previous, 2);"),
                new Case("cache.get(key)", "null != READ", "cache.replace(key, 2);", "cache.replace(key, 1, 2);"),
                new Case("cache.get(key)", "Objects.isNull(READ)", "alias.put(key, 1);", "alias.computeIfAbsent(key, k -> 1);"),
                new Case("cache.get(key)", "Objects.nonNull(READ)", "this.cache.remove(key);", "cache.remove(key, 1);"),
                new Case("cache.containsKey(key)", "enabled && (READ == false)", "this.cache.put(previous, 1);",
                        "this.cache.put(other, 1);"),
                new Case("cache.get(key)", "!(READ != null)", "key=previous; cache.put(key,1);", "key=other; cache.put(key,1);"),
                new Case("cache.containsKey(key)", "READ", "cache.put(key, 2);", "if (false) { cache.put(key, 2); }"));
    }

    @ParameterizedTest
    @MethodSource("operations")
    public void checksBothImmediateAndStoredObservations(Case sample) {
        CheckThenActRule direct = new CheckThenActRule();
        SplitConcurrentMapActionRule saved = new SplitConcurrentMapActionRule();
        assertThat(RuleTests.lines(direct, sample.code(false, true))).containsExactly(10);
        assertThat(RuleTests.lines(saved, sample.code(true, true))).containsExactly(10);
        assertThat(RuleTests.lines(direct, sample.code(true, true))).isEmpty();
        assertThat(RuleTests.lines(saved, sample.code(false, true))).isEmpty();
        assertThat(RuleTests.lines(direct, sample.code(false, false))).isEmpty();
        assertThat(RuleTests.lines(saved, sample.code(true, false))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (cache.containsKey(key)) { return; } alias.put(key, 1);",
            "if (alias.get(key) != null) { throw new IllegalStateException(); } cache.put(previous, 1);",
            "if (!cache.containsKey(key)) { synchronized (this) { cache.put(key, 1); } }",
            "synchronized (new Object()) { if (!cache.containsKey(key)) { cache.put(key, 1); } }"
    })
    public void shortCriticalSectionsAndEarlyReturnsKeepTheRisk(String action) {
        assertThat(RuleTests.check(new CheckThenActRule(), WORK.formatted(action))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "synchronized (this) { if (!cache.containsKey(key)) { cache.put(key, 1); } }",
            "gate.lock(); try { if (!cache.containsKey(key)) { cache.put(key, 1); } } finally { gate.unlock(); }",
            "ConcurrentMap<String,Integer> local = new ConcurrentHashMap<>(); if (!local.containsKey(key)) { local.put(key, 1); }",
            "if (!cache.containsKey(key)) { Runnable later = () -> cache.put(key, 1); }",
            "if (cache.containsKey(key)) { cache.put(other, 1); }",
            "if (cache.get(key) != null) { cache.remove(key, 1); }",
            "if (!cache.containsKey(key)) { cache.compute(key, (k,v) -> v == null ? 1 : v); }"
    })
    public void sameLockLocalMapsOtherKeysAndAtomicWritesAreNotSplitActions(String action) {
        assertThat(RuleTests.lines(new CheckThenActRule(), WORK.formatted(action))).isEmpty();
    }

    @Test
    public void savedObservationCanBePassedThroughAnAliasAndAnEarlyReturn() {
        String body = "Integer snapshot=cache.get(key); Integer old = snapshot; boolean exists=old != null;"
                + " if (exists) { return; } alias.put(key, 1);";
        assertThat(RuleTests.check(new SplitConcurrentMapActionRule(), WORK.formatted(body))).hasSize(1);
        assertThat(RuleTests.check(new SplitConcurrentMapActionRule(),
                WORK.formatted(body.replace("Integer old =", "snapshot=3; Integer old =")))).isEmpty();
    }

    @Test
    public void deterministicInterleavingOverwritesAConcurrentInsertOnlyForSeparatePut() throws InterruptedException {
        ConcurrentHashMap<String,Integer> map = new ConcurrentHashMap<>();
        boolean missing = !map.containsKey("entry");
        Thread competitor = Thread.startVirtualThread(() -> map.put("entry", 5));
        competitor.join();
        if (missing) {
            map.put("entry", 3);
        }
        assertThat(map.get("entry")).isEqualTo(3);
        map.clear();
        Integer previous = map.get("entry");
        competitor = Thread.startVirtualThread(() -> map.put("entry", 5));
        competitor.join();
        if (previous == null) {
            map.putIfAbsent("entry", 3);
        }
        assertThat(map.get("entry")).isEqualTo(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"!cache.containsKey(key)", "cache.get(key) == null", "Objects.isNull(cache.get(key))"})
    public void savedTestCanInvertTheObservation(String test) {
        String body = "boolean missing=" + test + "; if (missing) { alias.put(key, 1); }";
        assertThat(RuleTests.check(new SplitConcurrentMapActionRule(), WORK.formatted(body))).hasSize(1);
        assertThat(RuleTests.check(new SplitConcurrentMapActionRule(),
                WORK.formatted(body.replace("alias.put", "alias.putIfAbsent")))).isEmpty();
    }
}

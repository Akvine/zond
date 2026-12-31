package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.AccessOrderIterationRule;
import ru.akvine.zond.rules.performance.KeySetWithGetRule;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class MapTraversalPrecisionTest {
    private final KeySetWithGetRule lookup = new KeySetWithGetRule();
    private final AccessOrderIterationRule invalidation = new AccessOrderIterationRule();

    @Test
    public void savedViewsAndCallbacksKeepTheIdentityOfTheMapAndItsKey() {
        String code = """
                import java.util.*;
                import java.util.function.*;
                class Batch {
                    public void run(HashMap<String, Integer> indexes, Map<String, Integer> prices) {
                        Map<String, Integer> same = indexes;
                        Set<String> keys = Collections.unmodifiableMap(same).keySet();
                        Consumer<String> reader = id -> print(indexes.getOrDefault(id, 0));
                        keys.forEach(reader);
                        same.forEach((key, value) -> print(indexes.get(key)));
                        same.entrySet().stream().map(Map.Entry::getKey).mapToInt(indexes::get).sum();
                        for (Map.Entry<String, Integer> entry : same.entrySet()) {
                            String key = entry.getKey();
                            print(indexes.get(key));
                        }
                        keys.forEach(key -> print(prices.get(key)));
                        same.forEach((key, value) -> print(value));
                        same.keySet().stream().map(indexes::get).count();
                        same.keySet().stream().map(indexes::get);
                        same.keySet().stream().map(String::strip).mapToInt(indexes::get).sum();
                        same.keySet().stream().limit(1).mapToInt(indexes::get).sum();
                        for (String id : same.keySet()) { print(indexes.get(id)); break; }
                    }
                }
                """;
        assertThat(RuleTests.lines(lookup, code)).containsExactly(8, 9, 10, 11);
        assertThat(RuleTests.check(invalidation, code)).isEmpty();
    }

    @Test
    public void followsDelegationAcrossFilesButRejectsLookupsWithADifferentKey() {
        Map<String, String> files = Map.of("Prices.java", """
                import java.util.*;
                class Prices {
                    public static int read(String key, Map<String, Integer> values) { return value(values, key); }
                    public static int value(Map<String, Integer> values, String key) { return values.get(key); }
                    public static int fallback(String key, Map<String, Integer> values) { return values.get("all"); }
                }
                """, "Export.java", """
                import java.util.*;
                class Export {
                    public void export(Map<String, Integer> data) {
                        data.keySet().forEach(key -> send(Prices.read(key, data)));
                        data.keySet().forEach(key -> send(Prices.fallback(key, data)));
                    }
                }
                """);
        assertThat(RuleTests.checkProject(lookup, files)).extracting(Violation::line).containsExactly(4);
    }

    @Test
    public void concurrentUpdatesAndExplicitReplacementsAffectAdvice() {
        String code = """
                import java.util.*;
                import java.util.concurrent.*;
                class Cache {
                    public void reload(ConcurrentMap<String, Integer> data, Map<String, Integer> old) {
                        for (String key : data.keySet()) { print(data.get(key)); }
                        for (String key : data.keySet()) { data.put(key, 0); print(data.get(key)); }
                        for (Map.Entry<String, Integer> e : data.entrySet()) { e.setValue(0); print(data.get(e.getKey())); }
                        for (String key : old.keySet()) { key = "all"; print(old.get(key)); }
                        Set<String> keys = old.keySet();
                        old = new HashMap<>();
                        for (String key : keys) { print(old.get(key)); }
                    }
                }
                """;
        assertThat(RuleTests.check(lookup, code)).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(5);
            assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
        });
    }

    @Test
    public void runtimeDistinguishesLiveAccessFromSnapshotsAndBufferedStreams(@TempDir Path temp) throws Exception {
        List<String> operations = List.of(
                "for (String key : keys) { consume(map.get(key)); }",
                "for (String key : new ArrayList<>(keys)) { consume(map.get(key)); }",
                "for (String key : keys) { consume(map.get(key)); break; }",
                "for (Map.Entry<String, Integer> entry : map.entrySet()) { consume(map.get(entry.getKey())); }",
                "map.forEach((k, v) -> consume(map.get(k)));",
                "map.forEach((k, v) -> consume(v));",
                "map.keySet().stream().sorted().mapToInt(map::get).sum();",
                "map.keySet().stream().mapToInt(map::get).sum();",
                "map.keySet().stream().map(map::get).count();",
                "map.keySet().stream().limit(2).mapToInt(map::get).sum();",
                "map.keySet().stream().limit(1).mapToInt(map::get).sum();",
                "map.entrySet().stream().map(Map.Entry::getKey).mapToInt(map::get).sum();",
                "keys.forEach(k -> consume(Collections.unmodifiableMap(map).getOrDefault(k, 0)));");
        Map<String, String> cases = new LinkedHashMap<>();
        for (boolean access : List.of(true, false)) {
            for (int size : List.of(1, 8)) {
                for (String action : operations) {
                    String name = "MapProbe" + cases.size();
                    cases.put(name + ".java", probe(name, size, access, action));
                }
            }
        }
        List<String> differences = new ArrayList<>();
        try (URLClassLoader compiled = RuntimeSamples.compile(temp, cases)) {
            for (Map.Entry<String, String> sample : cases.entrySet()) {
                String type = sample.getKey().replace(".java", "");
                boolean failed = (boolean) compiled.loadClass(type).getMethod("execute").invoke(null);
                String source = sample.getValue();
                int warnings = RuleTests.check(invalidation, source).size();
                if (warnings != (failed ? 1 : 0) || failed && !RuleTests.check(lookup, source).isEmpty()) {
                    differences.add(type + " failed=" + failed + " warnings=" + warnings);
                }
            }
        }
        assertThat(differences).isEmpty();
    }

    public static String probe(String name, int size, boolean access, String action) {
        return """
                import java.util.*;
                public class %s {
                    private static final boolean ACCESS = %s;
                    public static void consume(int value) {}
                    public static boolean execute() {
                        Map<String, Integer> map = new LinkedHashMap<>(16, 0.75f, ACCESS);
                        for (int i = 1; i <= %d; i++) { map.put(Integer.toString(i), i); }
                        Set<String> keys = map.keySet();
                        try { %s }
                        catch (ConcurrentModificationException failure) { return true; }
                        return false;
                    }
                }
                """.formatted(name, access, size, action);
    }

    @Test
    public void countedMapViewDependsOnTheActualSpliterator() {
        String code = """
                import java.util.*;
                import java.util.concurrent.*;
                class Cache {
                    public void report(HashMap<String, Integer> fast, ConcurrentHashMap<String, Integer> changing) {
                        Map<String, Integer> lookup = fast;
                        lookup.keySet().stream().map(lookup::get).count();
                        changing.keySet().stream().map(changing::get).count();
                        fast.keySet().stream().map(fast::get).filter(Objects::nonNull).count();
                    }
                }
                """;
        assertThat(RuleTests.lines(lookup, code)).containsExactly(7, 8);
        Map<Integer, Integer> fast = new java.util.HashMap<>();
        Map<Integer, Integer> changing = new java.util.concurrent.ConcurrentHashMap<>();
        for (int i = 0; i < 32; i++) {
            fast.put(i, i);
            changing.put(i, i);
        }
        assertThat(readsOnCount(fast)).isZero();
        assertThat(readsOnCount(changing)).isEqualTo(changing.size());
    }

    public static int readsOnCount(Map<Integer, Integer> map) {
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        long count = map.keySet().stream().map(key -> {
            reads.incrementAndGet();
            return map.get(key);
        }).count();
        assertThat(count).isEqualTo(map.size());
        return reads.get();
    }
}

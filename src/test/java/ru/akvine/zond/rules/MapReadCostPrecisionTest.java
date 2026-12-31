package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.MapDoubleLookupRule;
import ru.akvine.zond.rules.performance.RepeatedMapReadRule;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

public class MapReadCostPrecisionTest {
    private static final String SOURCE = """
            import java.util.*;
            record Item(String key) {}
            class Row {
                String name;
                public String getName() { return name; }
                public void setName(String value) { name = value; }
            }
            class Index {
                public void clearIndex(Map<String, Integer> items) { items.clear(); }
                public void rename(Row row, String name) { row.setName(name); }
                public Integer value(Map<String, Integer> index, String key, String other, Row row,
                                     Item item, boolean enabled, String[] keys) {
                    Map<String, Integer> view = index;
                    Row alias = row;
                    %s
                }
            }
            """;
    private final MapDoubleLookupRule presence = new MapDoubleLookupRule();
    private final RepeatedMapReadRule repeated = new RepeatedMapReadRule();

    @ParameterizedTest
    @ValueSource(strings = {
            "return index.keySet().contains(key) ? view.get(key) : 0;",
            "Set<String> names = view.keySet(); if (!names.contains(key)) { return null; } return index.get(key);",
            "boolean found = index.containsKey(key); boolean copy = found; return copy ? index.get(key) : 0;",
            "if (index.containsKey(item.key())) { return view.get(item.key()); } return null;",
            "if (index.containsKey(keys[0])) { return view.get(keys[0]); } return null;",
            "if (index.containsKey(row.name)) { return view.get(alias.name); } return null;",
            "String k=row.getName(); return index.containsKey(row.getName()) ? view.get(k) : null;"
    })
    public void followsBackedViewsComponentsAndSavedKeys(String operation) {
        String model = SOURCE.formatted(operation);
        assertThat(RuleTests.check(presence, model)).hasSize(1);
        assertThat(RuleTests.check(repeated, model)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (index.containsKey(keys[0])) { keys[0] = other; return index.get(keys[0]); } return null;",
            "if (index.containsKey(row.name)) { alias.name=other; return view.get(row.name); } return null;",
            "if (index.containsKey(row.getName())) { alias.setName(other); return index.get(row.getName()); } return null;",
            "if (index.containsKey(row.getName())) { rename(alias,other); return index.get(row.getName()); } return null;",
            "if (index.containsKey(key)) { clearIndex(view); return index.get(key); } return null;",
            "if (enabled && index.containsKey(key)) { if (!enabled) { return index.get(key); } } return null;",
            "if (index.keySet().contains(key)) { return index.get(other); } return null;",
            "if (index.keySet().contains(key)) { view.keySet().remove(key); return index.get(key); } return null;"
    })
    public void rejectsMutationsAndDisjointPaths(String operation) {
        assertThat(RuleTests.check(presence, SOURCE.formatted(operation))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return index.get(key) != null ? view.get(key) : 0;",
            "Integer old = index.get(key); return index.get(key);",
            "return Objects.equals(index.get(key), view.get(key)) ? 0 : 1;",
            "if (view.get(keys[0]) == null) { return null; } return index.get(keys[0]);",
            "if (enabled) { Integer old = view.get(key); } if (enabled) { return index.get(key); } return 0;",
            "Integer old = index.get(item.key()); return view.get(item.key());",
            "Integer old = index.getOrDefault(key, 1); return view.getOrDefault(key, 1);",
            "Integer old = index.get(key); Integer next = index.get(key); return index.get(key);"
    })
    public void reportsOneRecommendationForRepeatedReadsOfOneEntry(String operation) {
        assertThat(RuleTests.check(repeated, SOURCE.formatted(operation))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (enabled) { return index.get(key); } return view.get(key);",
            "return enabled ? index.get(key) : index.get(key);",
            "Integer old = index.get(key); index.put(key,2); return index.get(key);",
            "Integer old = index.get(key); clearIndex(view); return index.get(key);",
            "Integer old = index.get(key); key=other; return view.get(key);",
            "Integer old = index.get(keys[0]); keys[0]=other; return index.get(keys[0]);",
            "Integer old = index.get(row.getName()); rename(alias,other); return view.get(row.getName());",
            "Integer old = index.getOrDefault(key, 1); return view.getOrDefault(key, 2);",
            "Runnable task = () -> index.get(key); return view.get(key);",
            "Integer old = index.get(key); return view.get(other);",
            "Integer old = index.get(key); return old;"
    })
    public void noUnsafeReuseAcrossChangesOrRetries(String operation) {
        assertThat(RuleTests.check(repeated, SOURCE.formatted(operation))).isEmpty();
    }

    @Test
    public void avoidsDuplicateAdviceAndDoesNotExposeLiterals() {
        String model = SOURCE.formatted("""
                if (index.containsKey("name@example.org")) {
                    Integer value = index.get("name@example.org");
                    return view.get("name@example.org");
                }
                return null;
                """);
        assertThat(RuleTests.check(presence, model)).singleElement().extracting(Violation::reportMessage)
                .asString().doesNotContain("name@example.org");
        assertThat(RuleTests.check(repeated, model)).isEmpty();
        String two = SOURCE.formatted("Integer a = index.get(\"name@example.org\"); return view.get(\"name@example.org\");");
        assertThat(RuleTests.check(repeated, two)).singleElement().extracting(Violation::reportMessage)
                .asString().doesNotContain("name@example.org");
    }

    @Test
    public void excludesConcurrentAndUnrelatedMapImplementations() {
        String twice = "return index.get(key) != null ? index.get(key) : null;";
        String model = SOURCE.formatted(twice);
        assertThat(RuleTests.check(repeated, model.replace("Map<String, Integer> index",
                "java.util.concurrent.ConcurrentMap<String, Integer> index"))).isEmpty();
        assertThat(RuleTests.check(repeated, model.replace("java.util.*", "vendor.Map"))).isEmpty();
        assertThat(RuleTests.check(presence, SOURCE.formatted("return index.containsKey(key) ? index.get(key) : null;")
                .replace("java.util.*", "vendor.Map"))).isEmpty();
    }

    public static final class Probe implements Comparable<Probe> {
        private int probes;

        @Override
        public int hashCode() {
            probes++;
            return 7;
        }

        @Override
        public int compareTo(Probe other) {
            probes++;
            return 0;
        }
    }

    @Test
    public void measuresSearchesInTheActualJdkImplementations() {
        for (Map<Probe, Integer> map : List.<Map<Probe, Integer>>of(new HashMap<>(), new LinkedHashMap<>(), new TreeMap<>())) {
            Probe key = new Probe();
            map.put(key, 17);
            key.probes = 0;
            Integer value = map.get(key) == null ? 0 : map.get(key);
            assertThat(key.probes).isEqualTo(2);
            key.probes = 0;
            Integer saved = map.get(key);
            assertThat(saved == null ? 0 : saved).isEqualTo(value);
            assertThat(key.probes).isOne();
        }
    }
}

package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.KeySetWithGetRule;
import ru.akvine.zond.rules.performance.LinearSearchInsteadOfMapRule;
import ru.akvine.zond.rules.performance.StreamInLoopRule;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

public class MapKeySearchPrecisionTest {
    private final LinearSearchInsteadOfMapRule search = new LinearSearchInsteadOfMapRule();
    private final KeySetWithGetRule read = new KeySetWithGetRule();
    private final StreamInLoopRule traversal = new StreamInLoopRule();

    @ParameterizedTest
    @ValueSource(strings = {
            "for (String key : keys) { if (key.equals(wanted)) { use(key); } }",
            "for (String key : keys) { if (!Objects.equals(wanted, key)) { continue; } use(index.get(key)); }",
            "for (String key : keys) { if (key.equals(wanted)) { use(index.get(key)); } }",
            "for (Map.Entry<String, Integer> e : index.entrySet()) { if (wanted.equals(e.getKey())) { use(e.getValue()); break; } }",
            "keys.forEach(key -> { if (Objects.equals(key, wanted)) { use(index.get(key)); } });",
            "index.forEach((key, value) -> { if (key.equals(wanted)) { use(value); } });",
            "keys.stream().anyMatch(wanted::equals);",
            "keys.stream().noneMatch(key -> key.equals(wanted));",
            "index.entrySet().stream().filter(e -> e.getKey().equals(wanted)).findFirst();",
            "keys.stream().filter(wanted::equals).map(index::get).findFirst();",
            "keys.stream().filter(key -> wanted.equals(key)).limit(1).map(index::get).toList();",
            "index.entrySet().stream().filter(e -> Objects.equals(e.getKey(), wanted)).count();"
    })
    public void directLookupIsSuggestedOnceEvenInsideAnotherTraversal(String operation) {
        for (String action : List.of(operation, "for (int i = 0; i < rounds; ++i) { " + operation + " }")) {
            assertThat(issues(action)).as(action).singleElement().satisfies(issue ->
                    assertThat(issue.message()).contains("одного ключа", "containsKey", "исходной Map"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "keys.stream().filter(key -> wanted.equals(key));",
            "keys.stream().filter(key -> wanted.equals(key)).limit(0).toList();",
            "keys.stream().limit(2).anyMatch(wanted::equals);",
            "keys.stream().anyMatch(key -> wanted.equalsIgnoreCase(key));",
            "keys.stream().anyMatch(key -> key.equals(key));",
            "keys.stream().anyMatch(key -> wanted.equals(key.strip()));",
            "keys.stream().anyMatch(key -> wanted.equals(key) || key.isBlank());",
            "keys.stream().anyMatch(key -> key.equals(next()));",
            "if (index.size() < 5) { index.keySet().stream().anyMatch(wanted::equals); }",
            "for (String key : keys) { if (key.equals(wanted)) { use(key); } break; }",
            "for (String key : keys) { if (key.equals(wanted)) { use(key); } else { use(wanted); } }",
            "for (String key : keys) { if (!key.equals(wanted)) { use(key); } }",
            "if (false) { keys.stream().anyMatch(wanted::equals); }",
            "index.containsKey(wanted);",
            "Map<String, Integer> identity = new IdentityHashMap<>(); identity.keySet().stream().anyMatch(wanted::equals);",
            "Map<String, Integer> byCase = new TreeMap<>(String.CASE_INSENSITIVE_ORDER); byCase.keySet().stream().anyMatch(wanted::equals);",
            "Map<String, Integer> cache = new LinkedHashMap<>(16, .75f, true); cache.putAll(index); cache.keySet().stream().anyMatch(wanted::equals);"
    })
    public void excludesNonEquivalentOrBoundedLookup(String action) {
        assertThat(issues(action)).isEmpty();
    }

    @Test
    public void mapValuesRemainDistinctFromTheKeys() {
        assertThat(issues("for (String key : keys) { if (!wanted.equals(key)) { use(index.get(key)); } }"))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("entrySet"));
    }

    @Test
    public void aMissingKeyDoesNotNeedALinearSearch() {
        AtomicInteger comparisons = new AtomicInteger();
        Map<Key, Integer> values = new HashMap<>();
        for (int i = 0; i < 512; i++) {
            values.put(new Key(i, comparisons), i);
        }
        Key absent = new Key(-1, comparisons);
        comparisons.set(0);
        boolean found = values.keySet().stream().anyMatch(absent::equals);
        assertThat(comparisons.get()).isEqualTo(values.size());
        comparisons.set(0);
        assertThat(values.containsKey(absent)).isEqualTo(found);
        assertThat(comparisons.get()).isLessThan(3);
    }

    public record Key(int id, AtomicInteger comparisons) {
        @Override
        public int hashCode() {
            return id;
        }

        @Override
        public boolean equals(Object other) {
            comparisons.incrementAndGet();
            return other instanceof Key key && id == key.id;
        }
    }

    public List<Violation> issues(String action) {
        String code = """
                import java.util.*;
                class Reader {
                    public void read(Map<String, Integer> index, String wanted, int rounds) {
                        Set<String> keys = index.keySet();
                        %s
                    }
                }
                """.formatted(action);
        List<SourceFile> sources = RuleTests.project(Map.of("Reader.java", code));
        return Stream.of(search.checkProject(sources), read.checkProject(sources), traversal.checkProject(sources))
                .flatMap(List::stream).toList();
    }
}

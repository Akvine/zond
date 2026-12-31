package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.EagerMapFallbackRule;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

public class EagerMapFallbackPrecisionTest {
    private final EagerMapFallbackRule rule = new EagerMapFallbackRule();

    @Test
    public void distinguishesAHitFromATrueMissInTheJdk() {
        Map<String, Integer> cache = new HashMap<>(Map.of("A", 1));
        AtomicInteger calls = new AtomicInteger(0);
        assertThat(cache.getOrDefault("A", calls.incrementAndGet())).isEqualTo(1);
        assertThat(cache.putIfAbsent("A", calls.incrementAndGet())).isEqualTo(1);
        assertThat(cache.computeIfAbsent("A", key -> calls.incrementAndGet())).isEqualTo(1);
        assertThat(calls.get()).isEqualTo(2);
        cache.put("empty", null);
        assertThat(cache.getOrDefault("empty", 7)).isNull();
        assertThat(cache.putIfAbsent("empty", 7)).isNull();
        assertThat(cache.get("empty")).isEqualTo(7);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "cache.getOrDefault(key, repository.findById(key));",
            "cache.putIfAbsent(key, remote.fetch(key));",
            "cache.getOrDefault(key, load(repository, key));",
            "cache.putIfAbsent(key, List.copyOf(rows));",
            "cache.putIfAbsent(key, new LinkedList<>(rows));",
            "cache.getOrDefault(key, rows.stream().sorted().toList());",
            "List<String> spare = new ArrayList<>(rows); cache.getOrDefault(key, spare);",
            "if (!cache.containsKey(key+1)) { cache.getOrDefault(key, new ArrayList<>(rows)); }",
            "if (!backup.containsKey(key)) { cache.getOrDefault(key, new ArrayList<>(rows)); }",
            "if (!cache.containsKey(key)) { cache.put(key, rows); cache.getOrDefault(key, new ArrayList<>(rows)); }"
    })
    public void reportsOnlyExpensiveEagerWork(String operation) {
        assertThat(RuleTests.check(rule, sample(operation))).singleElement().satisfies(finding ->
                assertThat(finding.message()).contains("при наличии ключа"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "cache.getOrDefault(key, List.of());",
            "cache.getOrDefault(key, new ArrayList<>(32));",
            "cache.putIfAbsent(key, new ArrayList<>());",
            "cache.computeIfAbsent(key, id -> repository.findById(id));",
            "cache.getOrDefault(key, new ArrayList<>(List.of(\"A\", \"B\")));",
            "if (!cache.containsKey(key)) { cache.putIfAbsent(key, repository.findById(key)); }",
            "if (cache.isEmpty()) { cache.putIfAbsent(key, new ArrayList<>(rows)); }",
            "if (cache.containsKey(key)) { return; } cache.getOrDefault(key, new ArrayList<>(rows));",
            "cache.getOrDefault(key, cache.containsKey(key) ? rows : new ArrayList<>(rows));",
            "if (cache.get(key) == null) { cache.putIfAbsent(key, remote.fetch(key)); }",
            "List<String> spare = new ArrayList<>(rows); use(spare); cache.getOrDefault(key, spare);",
            "List<String> spare = new ArrayList<>(rows); for (Integer id : ids) { cache.getOrDefault(id, spare); }",
            "Map<Integer,List<String>> empty = new HashMap<>(); empty.putIfAbsent(key, new ArrayList<>(rows));",
            "if (false) { cache.getOrDefault(key, new ArrayList<>(rows)); }"
    })
    public void allowsCheapSharedGuardedAndLazyDefaults(String operation) {
        assertThat(RuleTests.check(rule, sample(operation))).isEmpty();
    }

    public static String sample(String operation) {
        return """
                import java.util.*;
                @Repository interface ItemRepository { List<String> findById(int key); }
                @FeignClient interface PartnerClient { List<String> fetch(int key); }
                class Cache {
                    public List<String> load(ItemRepository repository, int key) {
                        return repository.findById(key);
                    }
                    public void use(Map<Integer, List<String>> cache, Map<Integer,List<String>> backup,
                                    int key, List<String> rows, List<Integer> ids, ItemRepository repository, PartnerClient remote) {
                        %s
                    }
                }
                """.formatted(operation);
    }
}

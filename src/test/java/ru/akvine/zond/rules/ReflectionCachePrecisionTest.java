package ru.akvine.zond.rules;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.HiddenReflectionInHotMethodRule;

import static org.assertj.core.api.Assertions.assertThat;

public class ReflectionCachePrecisionTest {
    private static final String STUDY = """
            import java.lang.reflect.Field;
            import java.util.*;
            class Indexer {
                private Map<Class<?>, Field[]> cache = new HashMap<>();
                private final Map<String, Integer> counts = new HashMap<>();
                public void index(List<Object> rows) {
                    for (Object row : rows) {
                        describe(row.getClass());
                    }
                }
                public Field[] describe(Class<?> type) {
                    %s
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {
            "counts.computeIfAbsent(type.getName(), k -> 0); return type.getDeclaredFields();",
            "int size = cache.size(); return type.getDeclaredFields();",
            "return cache.getOrDefault(type, type.getDeclaredFields());",
            "Field[] result = type.getDeclaredFields(); cache.put(type, result); return result;",
            "Field[] result = type.getDeclaredFields(); return cache.computeIfAbsent(type, k -> result);",
            "Map<Class<?>, Field[]> local = new HashMap<>(); return local.computeIfAbsent(type, k -> k.getDeclaredFields());",
            "cache.clear(); return cache.computeIfAbsent(type, k -> k.getDeclaredFields());",
            "return cache.computeIfAbsent(type, k -> { k.getDeclaredFields(); return null; });",
            "Field[] hit = cache.get(type); hit = null; if (hit != null) { return hit; } return type.getDeclaredFields();",
            "cache = new HashMap<>(); return cache.computeIfAbsent(type, k -> k.getDeclaredFields());",
            "if (counts.containsKey(type.getName())) { return null; } return type.getDeclaredFields();",
            "if (cache.containsKey(String.class)) { return null; } return type.getDeclaredFields();"
    })
    public void unrelatedLookupOrEagerWorkDoesNotProveReuse(String body) {
        assertThat(RuleTests.lines(new HiddenReflectionInHotMethodRule(), STUDY.formatted(body))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return cache.computeIfAbsent(type, k -> k.getDeclaredFields());",
            "return this.cache.computeIfAbsent(type, k -> type.getDeclaredFields());",
            "Field[] hit = cache.get(type); if (hit != null) { return hit; }"
                    + " Field[] result = type.getDeclaredFields(); cache.put(type, result); return result;",
            "if (!cache.containsKey(type)) { cache.put(type, type.getDeclaredFields()); } return cache.get(type);"
    })
    public void actualCacheHitAvoidsTheClassScan(String body) {
        assertThat(RuleTests.lines(new HiddenReflectionInHotMethodRule(), STUDY.formatted(body))).isEmpty();
    }
}

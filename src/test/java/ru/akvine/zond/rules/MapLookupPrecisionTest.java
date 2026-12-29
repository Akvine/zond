package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.MapDoubleLookupRule;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class MapLookupPrecisionTest {
    private static final String WORK = """
            import java.util.*;
            class Index {
                public Integer run(Map<String, Integer> cache, String key, String other) {
                    Map<String, Integer> alias=cache;
                    String saved=key;
                    %s
                    return null;
                }
            }
            """;
    private static final String FLAG = """
            import java.util.*;
            class Index {
                public boolean inspect(Map<String, Integer> cache, String key) {
                    %s
                }
            }
            """;
    private final MapDoubleLookupRule rule = new MapDoubleLookupRule();

    @ParameterizedTest
    @ValueSource(strings = {
            "if (cache.containsKey(key)) { return alias.get(saved); }",
            "if (!cache.containsKey(key)) { return null; } cache.remove(saved);",
            "boolean exists=cache.containsKey(key); if (exists) { return alias.get(key); }",
            "boolean exists=cache.containsKey(key); if (!exists) { throw new RuntimeException(); } return alias.get(saved);",
            "boolean exists=cache.containsKey(key); if (exists && alias.get(key) > 2) { return 1; }",
            "if (!cache.containsKey(key)) { alias.put(saved, 1); }",
            "if (cache.containsKey(key)) { key=saved; return cache.get(key); }",
            "if (cache.containsKey(key)) { return alias.getOrDefault(key, 0); }",
            "if (cache.containsKey(key)) { alias.remove(key); }",
            "if ((cache).containsKey((key))) { return (cache).get((key)); }",
            "if (cache.containsKey(key.strip())) { return cache.get(key.strip()); }"
    })
    public void followsReadsWithoutLosingTheirBinding(String body) {
        assertThat(RuleTests.check(rule, WORK.formatted(body))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (cache.containsKey(key)) { alias.clear(); return cache.get(key); }",
            "if (cache.containsKey(key)) { cache.remove(key, 2); return cache.get(key); }",
            "if (cache.containsKey(key)) { alias.keySet().remove(key); return cache.get(key); }",
            "if (cache.containsKey(key)) { key=other; return cache.get(key); }",
            "if (cache.containsKey(key)) { saved=other; return cache.get(saved); }",
            "if (cache.containsKey(key)) { cache=new HashMap<>(); return cache.get(key); }",
            "if (cache.containsKey(key)) { Runnable action = () -> cache.get(key); }",
            "if (cache.containsKey(key)) { if (false) { return cache.get(key); } }",
            "if (cache.containsKey(key)) { throw new IllegalStateException(); } cache.put(key, 3);",
            "boolean exists=cache.containsKey(key); exists=true; if (exists) { return cache.get(key); }",
            "Iterator<String> i=cache.keySet().iterator(); if (cache.containsKey(i.next())) { return cache.get(i.next()); }"
    })
    public void differentBindingsMutationAndDetachedCallbacksAreNotRepeatLookups(String body) {
        assertThat(RuleTests.check(rule, WORK.formatted(body))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return CHECK && cache.get(key) == null;",
            "return !CHECK || cache.get(key) != null;",
            "return CHECK ? Objects.isNull(cache.get(key)) : false;",
            "if (!CHECK) { return false; } return cache.get(key) == null;",
            "if (CHECK) { return null == cache.get(key); } return false;",
            "if (CHECK) { return null != cache.get(key); } return true;"
    })
    public void retainsTheDistinctionBetweenAnAbsentKeyAndAStoredNull(String expression) {
        String read = "cache.containsKey(key)";
        assertThat(RuleTests.check(rule, FLAG.formatted(expression.replace("CHECK", read)))).isEmpty();
        assertThat(RuleTests.check(rule, FLAG.formatted(
                "boolean found=" + read + "; " + expression.replace("CHECK", "found")))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return CHECK && cache.get(key) != null;",
            "return !CHECK || cache.get(key) == null;",
            "return CHECK ? Objects.nonNull(cache.get(key)) : false;",
            "if (!CHECK) { return false; } return cache.get(key) != null;",
            "if (CHECK) { return null != cache.get(key); } return false;"
    })
    public void checkingOnlyWhetherTheValueIsNonNullStillRepeatsTheLookup(String expression) {
        String read = "cache.containsKey(key)";
        assertThat(RuleTests.check(rule, FLAG.formatted(expression.replace("CHECK", read)))).hasSize(1);
        assertThat(RuleTests.check(rule, FLAG.formatted(
                "boolean found=" + read + "; " + expression.replace("CHECK", "found")))).hasSize(1);
    }

    @Test
    public void aNullValueAndAnAbsentKeyDoProduceDifferentResultsInHashMap() {
        Map<String,Integer> entries = new HashMap<>();
        assertThat(entries.containsKey("item") && entries.get("item") == null).isFalse();
        entries.put("item", null);
        assertThat(entries.containsKey("item") && entries.get("item") == null).isTrue();
        entries.put("item", 1);
        assertThat(entries.containsKey("item") && entries.get("item") == null).isFalse();
    }

    @Test
    public void distinguishesAChangingKeyFromAKeyBuiltFromItsParameters() {
        String code = """
                import java.util.*;
                class Keys {
                    private final Map<String,Integer> index = new HashMap<>();
                    private int counter;
                    private String key(String... parts) { return String.join(".", parts); }
                    private String rotate() { return "item-" + counter++; }
                    public Integer find(String prefix) {
                        if (index.containsKey(key(prefix, "key"))) { return index.get(key(prefix, "key")); }
                        if (index.containsKey(rotate())) { return index.get(rotate()); }
                        return 0;
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, code)).containsExactly(8);
    }
}

package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.EagerMapFallbackRule;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class MapEntryStatePrecisionTest {
    private final EagerMapFallbackRule rule = new EagerMapFallbackRule();

    @ParameterizedTest
    @ValueSource(strings = {
            "alias.put(key, null);",
            "cache.put(key, existing); cache.put(key, null);",
            "cache.put(key, null); cache.remove(other);",
            "cache.put(other, existing); alias.put(key, null);",
            "if (!cache.containsKey(key)) { cache.put(key, null); BODY }",
            "cache.put(key, null); if (alias.get(key) == null) { BODY }",
            "cache.put(key, null); if (Objects.isNull(alias.get(key))) { BODY }"
    })
    public void nullMappingIsAMissOnlyForPutIfAbsent(String before) {
        String body = "cache.METHOD(key, repository.findById(key));";
        String code = before.contains("BODY") ? before.replace("BODY", body) : before + body;
        String setup = declaration() + "Map<Integer,List<String>> alias = cache;\n" + code;
        assertThat(check(setup.replace("METHOD", "getOrDefault"))).hasSize(1);
        assertThat(check(setup.replace("METHOD", "putIfAbsent"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "cache.put(other, existing);",
            "cache.put(key, existing); key = other;",
            "cache.put(key, existing); cache.remove(key);",
            "alias.put(key, existing); cache.clear();",
            "cache.putAll(Map.of(other, existing));",
            "cache.put(key, existing); alias.remove(key);"
    })
    public void tracksTheQueriedKeyInsteadOfTestingOnlyWhetherTheMapIsEmpty(String before) {
        String prefix = declaration() + "Map<Integer,List<String>> alias = cache;\n" + before;
        assertThat(check(prefix + "cache.getOrDefault(key, repository.findById(key));")).isEmpty();
        assertThat(check(prefix + "cache.putIfAbsent(key, repository.findById(key));")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "cache.put(key, existing);",
            "alias.put(key, existing); cache.remove(other);",
            "cache.putAll(Map.of(key, existing));",
            "cache.put(other, existing); key = other;",
            "cache.put(key, null); cache.put(key, existing);",
            "writeThrough(alias);",
            "if (uncertain) { cache.put(key, existing); }",
            "cache.put(unknown, existing);"
    })
    public void updatesAliasingAndEscapesDoNotHidePotentialHits(String before) {
        String prefix = declaration() + "Map<Integer,List<String>> alias = cache;\n" + before;
        assertThat(check(prefix + "cache.getOrDefault(key, repository.findById(key));")).hasSize(1);
        assertThat(check(prefix + "cache.putIfAbsent(key, repository.findById(key));")).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (int i = 0; i < ids.size(); i++) { PUT }",
            "for (int i = ids.size() - 1; i >= 0; --i) { PUT }",
            "HashSet<Integer> set = new HashSet<>(ids); for (Integer i : set) { PUT }",
            "LinkedHashSet<Integer> set = new LinkedHashSet<>(ids); set.forEach(i -> { PUT });",
            "ids.stream().distinct().forEach(i -> { PUT });",
            "IntStream.range(0, ids.size()).forEach(i -> { PUT });",
            "ids.stream().distinct().filter(i -> i >= 0).forEach(i -> { PUT });"
    })
    public void distinguishesUniqueKeysFromCollidingProjections(String loop) {
        String body = declaration() + loop.replace("PUT", "cache.putIfAbsent(i, repository.findById(i));")
                + "\nconsume(cache);";
        assertThat(check(body)).isEmpty();
        assertThat(check(body.replace("putIfAbsent(i,", "putIfAbsent(i % 8,"))).singleElement()
                .satisfies(issue -> assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (Integer i : ids) { PUT }",
            "for (int round = 0; round < 2; round++) { for (int i = 0; i < ids.size(); ++i) { PUT } }",
            "for (int i = 0; i < ids.size(); ++i) { i = i % 8; PUT }",
            "for (int i = 0; i < ids.size(); ++i) { PUT cache.put(i + 1, existing); }",
            "ids.stream().distinct().map(i -> i % 8).forEach(i -> { PUT });",
            "cache.put(key, existing); ids.stream().distinct().forEach(i -> { PUT });"
    })
    public void invalidatesTheUniquenessProofOnRepetitionOrAdditionalWrites(String loop) {
        assertThat(check(declaration() + loop.replace("PUT", "cache.putIfAbsent(i, repository.findById(i));"))).hasSize(1);
    }

    @Test
    public void aReadInANestedLoopCanObserveTheLastOuterIteration() {
        String code = declaration() + """
                for (int round = 0; round < 2; round++) {
                    for (int i : ids) { consume(cache.getOrDefault(i, repository.findById(i))); }
                    cache.put(1, existing);
                }
                """;
        assertThat(check(code)).hasSize(1);
    }

    @Test
    public void verifiesUnusedCalculationsInsteadOfAssumingEveryAttemptWasAnInsertion() {
        List<Integer> ids = IntStream.range(0, 256).map(i -> i % 128).boxed().toList();
        assertThat(wasted(ids)).isEqualTo(128);
        assertThat(wasted(ids.stream().distinct().toList())).isZero();
        assertThat(wasted(ids.stream().distinct().map(i -> i % 8).toList())).isEqualTo(120);
    }

    public static int wasted(List<Integer> ids) {
        Map<Integer, List<Integer>> cache = new HashMap<>();
        AtomicInteger evaluations = new AtomicInteger();
        ids.forEach(i -> cache.putIfAbsent(i, new ArrayList<>(List.of(evaluations.incrementAndGet()))));
        return evaluations.get() - cache.size();
    }

    public static String declaration() {
        return "Map<Integer,List<String>> cache = new HashMap<>(64);\n";
    }

    public List<Violation> check(String body) {
        String source = """
                import java.util.*;
                import java.util.stream.*;
                @Repository interface ItemRepository { List<String> findById(int key); }
                class Query {
                    public void build(ItemRepository repository, List<Integer> ids, boolean uncertain, int unknown) {
                        List<String> existing = List.of();
                        int key = 1;
                        int other = 2;
                        %s
                    }
                }
                """.formatted(body);
        return RuleTests.check(rule, source);
    }
}

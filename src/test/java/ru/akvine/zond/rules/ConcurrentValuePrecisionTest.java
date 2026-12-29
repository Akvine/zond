package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.ConcurrentMapMutableValueRule;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

public class ConcurrentValuePrecisionTest {
    private static final String SERVICE = """
            import java.util.*;
            import java.util.concurrent.*;
            class Index {
                private final Map<Integer, List<Integer>> cache = new ConcurrentHashMap<>();
                public void update() {
                    %s
                }
            }
            """;

    @Test
    public void twoThreadsReceiveTheSameMutableObjectOutsideTheMapOperation() throws Exception {
        Map<Integer, List<Integer>> cache = new ConcurrentHashMap<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<List<Integer>> first = pool.submit(() -> cache.computeIfAbsent(3, ArrayList::new));
            Future<List<Integer>> second = pool.submit(() -> cache.computeIfAbsent(3, key -> new ArrayList<>()));
            List<Integer> left = first.get(5, TimeUnit.SECONDS);
            List<Integer> right = second.get(5, TimeUnit.SECONDS);
            assertThat(left).isSameAs(right);
            right.add(7);
            assertThat(left).containsExactly(7);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "List<Integer> items = cache.computeIfAbsent(3, ArrayList::new); items.add(5);",
            "List<Integer> first = cache.computeIfAbsent(3, k -> new ArrayList<>()); "
                    + "List<Integer> second = first; second.addLast(2);",
            "cache.computeIfAbsent(3, k -> { return new LinkedList<>(); }).addLast(1);",
            "cache.computeIfAbsent(3, k -> new ArrayList<>()); cache.get(3).add(5);",
            "Map<Integer,List<Integer>> alias = cache; alias.computeIfAbsent(3, k -> new ArrayList<>()).add(5);",
            "java.util.function.Function<Integer,List<Integer>> create = k -> new ArrayList<>(); cache.computeIfAbsent(3, create).add(7);",
            "synchronized (new Object()) { cache.computeIfAbsent(3, k -> new ArrayList<>()).add(7); }"
    })
    public void outsideUpdatePreservesTheIdentityOfThePublishedValue(String body) {
        assertThat(RuleTests.check(new ConcurrentMapMutableValueRule(), SERVICE.formatted(body))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "List<Integer> items = cache.computeIfAbsent(3, k -> new ArrayList<>()); items = new ArrayList<>(); items.add(5);",
            "List<Integer> items = cache.computeIfAbsent(3, k -> new ArrayList<>()); new ArrayList<>(items).add(5);",
            "cache.computeIfAbsent(3, k -> new ArrayList<>()); cache.get(4).add(5);",
            "cache.computeIfAbsent(3, k -> new ArrayList<>()); cache.put(3, new CopyOnWriteArrayList<>()); cache.get(3).add(5);",
            "cache.computeIfAbsent(3, k -> new CopyOnWriteArrayList<>()).add(3);",
            "cache.computeIfAbsent(3, k -> Collections.synchronizedList(new ArrayList<>())).add(3);",
            "synchronized (cache) { cache.computeIfAbsent(3, k -> new ArrayList<>()).add(4); }",
            "List<Integer> items = cache.computeIfAbsent(3, ArrayList::new); synchronized (items) { items.clear(); }",
            "Map<Integer,List<Integer>> scratch = new ConcurrentHashMap<>(); scratch.computeIfAbsent(3, k -> new ArrayList<>()).add(5);",
            "cache.computeIfAbsent(3, k -> new ArrayList<>()).size();"
    })
    public void protectedReplacedOrIndependentValuesDoNotWarn(String body) {
        assertThat(RuleTests.check(new ConcurrentMapMutableValueRule(), SERVICE.formatted(body))).isEmpty();
    }

    @Test
    public void localMapCapturedByParallelActionCanBeShared() {
        String body = """
                Map<Integer,List<Integer>> shared = new ConcurrentHashMap<>();
                List.of(1,2,3).parallelStream().forEach(n -> {
                    Map<Integer,List<Integer>> local = new ConcurrentHashMap<>();
                    local.computeIfAbsent(3, k -> new ArrayList<>()).add(n);
                    shared.computeIfAbsent(3, k -> new ArrayList<>()).add(n);
                });
                """;
        List<Violation> findings = RuleTests.check(new ConcurrentMapMutableValueRule(), SERVICE.formatted(body));
        assertThat(findings).extracting(Violation::line).containsExactly(10);
    }

    @Test
    public void pathExplainsTheFactoryAndTheLaterWriteOnlyWhenRequested() {
        String body = SERVICE.formatted("""
                List<Integer> shared = cache.computeIfAbsent(3, key -> new ArrayList<>());
                shared.add(1);
                """);
        ConcurrentMapMutableValueRule rule = new ConcurrentMapMutableValueRule();
        assertThat(RuleTests.check(rule, body)).singleElement().satisfies(item -> assertThat(item.steps()).isEmpty());
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.check(rule, body)).singleElement().satisfies(item -> {
            assertThat(item.line()).isEqualTo(7);
            assertThat(item.steps()).extracting(Violation.Step::line).containsExactly(6, 7);
        });
    }
}

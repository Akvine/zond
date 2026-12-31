package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.ConstantConditionRule;
import ru.akvine.zond.rules.logical.IndexOutOfBoundsRule;
import ru.akvine.zond.rules.logical.InvalidRandomRangeRule;
import ru.akvine.zond.rules.performance.InvariantTransformRule;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.SplittableRandom;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;

public class RandomRangePrecisionTest {
    private final ConstantConditionRule condition = new ConstantConditionRule();
    private final InvalidRandomRangeRule invalid = new InvalidRandomRangeRule();

    @Test
    public void detectsAnImpossibleRetryAndDoesNotRecommendOptimizingTheSinglePass() {
        String code = """
                import java.util.Random;
                class Mask {
                    private final Random source = new Random();
                    public long choose(String original, long low, long high) {
                        long drawn;
                        do {
                            drawn = source.longs(low, high + 1).findAny().orElseThrow();
                        } while (drawn == Long.parseLong(original) && drawn > high);
                        return drawn;
                    }
                }
                """;
        assertThat(RuleTests.lines(condition, code)).containsExactly(8);
        assertThat(RuleTests.check(new InvariantTransformRule(), code)).isEmpty();
        String actualRetry = code.replace(" && drawn > high", "");
        assertThat(RuleTests.check(condition, actualRetry)).isEmpty();
        assertThat(RuleTests.lines(new InvariantTransformRule(), actualRetry)).containsExactly(8);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "int x = rng.nextInt(n); if (n <= x) { fail(); }",
            "int x = rng.nextInt(n); if (x < 0) { fail(); }",
            "int x = rng.nextInt(min, n); if (x == n) { fail(); }",
            "int x = rng.nextInt(min, n); int copy = x; if (copy >= min) { use(x); }",
            "long x = rng.nextLong(min, n); if (x < n) { use(x); }",
            "long x = rng.longs(min, n + 1L).findFirst().getAsLong(); if (x > n) { fail(); }",
            "int x = rng.ints(6, min, n).filter(i -> i != 0).findAny().orElseThrow(); if (x < min) { fail(); }",
            "int x = ThreadLocalRandom.current().nextInt(min, n); if (x >= n) { fail(); }",
            "long x = RandomGenerator.getDefault().nextLong(n); if (x < 0) { fail(); }"
    })
    public void understandsInclusiveAndExclusiveBoundsThroughLocalCopies(String body) {
        assertThat(RuleTests.check(condition, method(body))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "int x = rng.nextInt(n); if (x == 0) { log(x); }",
            "int x = rng.nextInt(min, n); if (x == min) { log(x); }",
            "int x = rng.nextInt(min, n + 1); if (x >= n) { log(x); }",
            "int x = rng.nextInt(min, n); n--; if (x >= n) { log(x); }",
            "int x = rng.nextInt(min, n); x++; if (x >= n) { log(x); }",
            "int x = rng.nextInt(min, n); if (switchKey) { x = n; } if (x == n) { log(x); }",
            "int x = rng.ints(min, n).map(i -> i + 1).findFirst().getAsInt(); if (x >= n) { log(x); }",
            "long x = rng.longs(8).findAny().getAsLong(); if (x >= 8) { log(x); }",
            "int x = rng.ints(min, n).filter(i -> i < 10).findFirst().orElse(n); if (x >= n) { log(x); }"
    })
    public void doesNotTransferBoundsThroughUpdatesOrArbitraryConversions(String body) {
        assertThat(RuleTests.check(condition, method(body))).isEmpty();
    }

    @Test
    public void numericIntervalsReachTheArrayBoundsRule() {
        String arrays = """
                import java.util.*;
                class Access {
                    public int read(Random rng) {
                        int[] array = new int[4];
                        int inside = rng.nextInt(0, 4);
                        int invalid = rng.nextInt(4, 10);
                        return array[inside] + array[invalid];
                    }
                }
                """;
        assertThat(RuleTests.lines(new IndexOutOfBoundsRule(), arrays)).containsExactly(7);
    }

    @Test
    public void respectsValidationExceptionHandlersAndProjectTypes() {
        assertThat(RuleTests.check(invalid, method("if (n <= 0) { rng.nextInt(n); }"))).hasSize(1);
        assertThat(RuleTests.check(invalid, method("if (n <= 0) { return; } rng.nextInt(n);"))).isEmpty();
        assertThat(RuleTests.check(invalid, method("try { rng.nextInt(0); } catch (IllegalArgumentException expected) {}")))
                .isEmpty();
        String shadow = """
                class Random {
                    public int nextInt(int n) { return read(); }
                }
                class Draw {
                    public boolean run(Random rng, int n) {
                        int value = rng.nextInt(0);
                        if (value >= n) { return true; }
                        return false;
                    }
                }
                """;
        assertThat(RuleTests.check(invalid, shadow)).isEmpty();
        assertThat(RuleTests.check(condition, shadow)).isEmpty();
    }

    @Test
    public void usesJdkExceptionsAsAnOracleForAllIntegerOverloads(@TempDir Path temp) throws Exception {
        Map<String, String> examples = new LinkedHashMap<>();
        for (String receiver : List.of("new Random(17L)", "new SplittableRandom(21L)", "ThreadLocalRandom.current()")) {
            for (String operation : List.of("nextInt(0)", "nextInt(-2, -1)", "nextLong(8, 8)", "nextLong(4)",
                    "ints(-2)", "ints(0L)", "ints(1L, -4, 1)", "longs(0L, 3, 1)", "longs(3L, 1, 2)",
                    "longs(5, 2)", "nextInt(Integer.MAX_VALUE + 1)", "nextLong(Long.MIN_VALUE, Long.MAX_VALUE)")) {
                String type = "Generator" + examples.size();
                examples.put(type + ".java", """
                        import java.util.*;
                        import java.util.concurrent.ThreadLocalRandom;
                        public class %s {
                            public static void run() { %s.%s; }
                        }
                        """.formatted(type, receiver, operation));
            }
        }
        List<String> differences = new ArrayList<>();
        try (URLClassLoader compiled = RuntimeSamples.compile(temp, examples)) {
            for (Map.Entry<String, String> sample : examples.entrySet()) {
                String name = sample.getKey().replace(".java", "");
                boolean thrown = false;
                try {
                    compiled.loadClass(name).getMethod("run").invoke(null);
                } catch (java.lang.reflect.InvocationTargetException problem) {
                    assertThat(problem.getCause()).isInstanceOf(IllegalArgumentException.class);
                    thrown = true;
                }
                int hits = RuleTests.check(invalid, sample.getValue()).size();
                if (hits != (thrown ? 1 : 0)) {
                    differences.add(name + " invalid=" + thrown + " hits=" + hits);
                }
            }
        }
        assertThat(differences).isEmpty();
    }

    @Test
    public void bothEndsOfTheInclusiveVariantCanActuallyOccur() {
        for (RandomGenerator generator : List.of(new Random(5), new SplittableRandom(7))) {
            long[] draws = generator.longs(2048, -5, 7 + 1).toArray();
            assertThat(draws).contains(-5L, 7L);
            assertThat(java.util.Arrays.stream(draws).allMatch(number -> number >= -5 && number <= 7)).isTrue();
        }
    }

    public static String method(String body) {
        return """
                import java.util.*;
                import java.util.concurrent.ThreadLocalRandom;
                import java.util.random.RandomGenerator;
                class Selection {
                    public void check(Random rng, int min, int n, boolean switchKey) {
                        %s
                    }
                }
                """.formatted(body);
    }
}

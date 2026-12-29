package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.TestSharedStaticStateRule;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

public class SharedStatePrecisionTest {
    public record State(String field, String mutation, String reset, String accumulation) {
    }

    public static Stream<State> fields() {
        return Stream.of(
                new State("int count", "count++;", "count = 0;", "count += 2;"),
                new State("List<Integer> count = new ArrayList<>()", "count.add(1);",
                        "count.clear();", "count.add(2);"),
                new State("Map<Integer, Integer> count = new HashMap<>()", "count.computeIfPresent(1, (k,v) -> v + 1);",
                        "count.clear();", "count.remove(2);"),
                new State("StringBuilder count = new StringBuilder()", "count.append(7);",
                        "count.setLength(0);", "count.append(1);"),
                new State("AtomicInteger count = new AtomicInteger()", "count.updateAndGet(i -> i + 1);",
                        "count.set(1);", "count.getAndIncrement();"));
    }

    public List<Integer> lines(String body) {
        return RuleTests.lines(new TestSharedStaticStateRule(), """
                class ExampleTest {
                    %s
                }
                """.formatted(body));
    }

    public List<Integer> check(State state, String setup, String exercise) {
        return lines("""
                private static %s;
                private boolean enabled;
                @BeforeEach public void before() { %s }
                @Test public void exercise() { %s }
                """.formatted(state.field(), setup, exercise));
    }

    @ParameterizedTest
    @MethodSource("fields")
    public void anUnconditionalResetIsDifferentFromAnAccumulationOrAGuardedCleanup(State state) {
        assertThat(check(state, state.reset(), state.mutation())).isEmpty();
        assertThat(check(state, state.accumulation(), state.mutation())).containsExactly(5);
        assertThat(check(state, "if (enabled) {" + state.reset() + "}", state.mutation())).containsExactly(5);
        assertThat(check(state, "if (!enabled) { return; } " + state.reset(), state.mutation())).containsExactly(5);
    }

    @ParameterizedTest
    @MethodSource("fields")
    public void resolvesTheDeclarationAtTheWriteIncludingQualifiedAndShadowedFields(State state) {
        assertThat(check(state, "", "int count = 0; ExampleTest." + state.mutation())).containsExactly(5);
        assertThat(check(state, "", "int count = 0; count++;")).isEmpty();
        assertThat(check(state, "", "other." + state.mutation())).isEmpty();
        assertThat(check(state, "", state.mutation() + " {int count = 0; count++;}")).containsExactly(5);
    }

    @Test
    public void respectsArrayElementWritesAndNeverTreatsOneElementAsAFullReset() {
        assertThat(lines("""
                private static final int[] values = new int[10];
                @AfterEach public void cleanup() { values[0] = 0; }
                @Test public void exercise() { values[1]++; }
                """)).containsExactly(4);
        assertThat(lines("""
                private static final int[] values = new int[10];
                @Test public void exercise() { int[] values = new int[3]; values[1]++; }
                """)).isEmpty();
    }

    @Test
    public void helperOverloadsCyclesAndConditionalCleanupAreSeparated() {
        String body = """
                private static int shared;
                private boolean enabled;
                @AfterEach public void cleanup() { %s }
                public void clear() { shared = 0; }
                public void update() { if (enabled) { enter(); } shared++; }
                public void update(int n) { System.out.println(n); }
                public void enter() { update(); }
                @Test public void exercise() { %s }
                """;
        assertThat(lines(body.formatted("clear();", "enter();"))).isEmpty();
        assertThat(lines(body.formatted("if (enabled) {clear();}", "enter();"))).containsExactly(6);
        assertThat(lines(body.formatted("", "update(1);"))).isEmpty();
        assertThat(lines(body.formatted("", "other.enter();"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"shared += 1;", "shared = shared + 1;", "if (enabled) {shared = 0;}",
            "Runnable later = () -> shared = 0;", "shared++;", "this.shared = ExampleTest.shared * 2;"})
    public void anActionThatDoesNotDiscardThePreviousValueIsNotAReset(String action) {
        assertThat(lines("""
                @SuppressWarnings("unused") private static int shared;
                private boolean enabled;
                @BeforeEach public void prepare() { %s }
                @RepeatedTest(2) public void exercise() { ++shared; }
                """.formatted(action))).containsExactly(5);
    }

    @Test
    public void ignoresLifecycleFieldsAndUninvokedLocalClasses() {
        assertThat(lines("""
                @Container private static Object managed;
                private static int shared;
                @Test public void exercise() {
                    managed = null;
                    class Later { public void prepare() { shared++; } }
                    Runnable unused = () -> shared++;
                }
                """)).isEmpty();
    }
}

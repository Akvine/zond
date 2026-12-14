package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.codesmell.UnusedCodeRule;

public class PrivateMembersPrecisionTest {
    private final Rule rule = new UnusedCodeRule();

    @Test
    public void mapCallbacksIdentifyKeysValuesAndMergeArguments() {
        String source = """
                class Registry {
                    public static class Key {
                        private Key touch() { return this; }
                        private Value create() { return new Value(); }
                    }
                    public static class Value {
                        private Value touch() { return this; }
                        private Value create() { return this; }
                    }
                    public void update(Map<Key, Value> items, Key id, Value fresh) {
                        items.compute(id, (key, old) -> old == null ? new Value() : old.touch());
                        items.computeIfAbsent(id, key -> key.create());
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(3, 8);
        for (String operation : List.of("items.computeIfPresent(id, (key, old) -> old.touch());",
                "items.replaceAll((key, old) -> old.touch());",
                "items.merge(id, fresh, (old, other) -> other.touch());",
                "items.merge(id, fresh, (old, other) -> old.touch().touch());")) {
            String variant = source.replace("items.compute(id, (key, old) -> old == null ? new Value() : old.touch());",
                    operation);
            assertThat(RuleTests.lines(rule, variant)).as(operation).containsExactly(3, 8);
        }
    }

    @Test
    public void unresolvedLambdaReceiverIsNotAClassNamedAfterTheParameter() {
        String source = """
                class Registry {
                    public static class Item {
                        private void apply() {}
                        private void obsolete() {}
                    }
                    public void update() { customCallback(value -> value.apply()); }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(4);
    }

    @Test
    public void selfRecursionDoesNotKeepAFieldOrTheMethodAlive() {
        String source = """
                class Work {
                    private int state;
                    private int compute(int n) { return n == 0 ? state : compute(n - 1); }
                    public int run() { return 0; }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(2, 3);
        assertThat(RuleTests.lines(rule, source.replace("return 0;", "return compute(1);"))).isEmpty();
    }

    @Test
    public void cyclesWithCallersBelongToTheProjectRuleButDoNotKeepFieldsAlive() {
        String source = """
                class Work {
                    private int state;
                    private void first(int unused) { second(); }
                    private void second() { consume(state); first(2); }
                    public void run() {}
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(2);
        assertThat(RuleTests.lines(rule, source.replace("run() {}", "run() { second(); }"))).containsExactly(3);
    }

    @Test
    public void localAndLambdaNamesDoNotCountAsFieldAccess() {
        String source = """
                class Work {
                    private int count;
                    private String text;
                    public void run(int count, List<String> values) {
                        values.forEach(text -> consume(text));
                        consume(count);
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(2, 3);
        assertThat(RuleTests.lines(rule, source.replace("consume(text)", "consume(this.text)")
                .replace("consume(count)", "consume(this.count)"))).isEmpty();
    }

    @Test
    public void callbackNeedsAPathFromACallerAndItsSignatureIsFixed() {
        String source = """
                class Work {
                    private int state;
                    private void accept(String value) { consume(state); }
                    public void run() {
                        Consumer<String> callback = this::accept;
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(2, 3);
        assertThat(RuleTests.lines(rule, source.replace("this::accept;", "this::accept; publish(callback);"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("this::accept", "text -> accept(text)"))).containsExactly(2, 3);
    }

    @Test
    public void separateOwnersAndOverloadsAreNotMergedByName() {
        String source = """
                class First {
                    private int count;
                    private void emit(int value) { consume(value); }
                    private void emit(String value) { consume(value); }
                    private void emit() {}
                    public void run() { emit(42); }
                }
                class Second {
                    private int count;
                    private void emit() { consume(count); }
                    public void run() { emit(); }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(2, 4, 5);
    }

    @Test
    public void reflectionUsesOnlyTheNamedMemberOnTheSpecifiedOwner() {
        String source = """
                class First {
                    private String payload;
                    private void work() {}
                    public void run() throws Exception {
                        final String name = "pay" + "load";
                        First.class.getDeclaredField(name);
                        First.class.getDeclaredMethod("work");
                    }
                }
                class Second {
                    private String payload;
                    private void work() {}
                    public void run() { log("payload", "work"); }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(11, 12);
    }

    @Test
    public void frameworkCallbacksKeepPrivateHelpersAndTheirFieldsAlive() {
        String source = """
                @Scheduled(fixedDelay = 1000)
                @interface Poll {}
                class Work {
                    private int state;
                    private void update() { state++; }
                    @Poll private void tick() { update(); }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("@Poll private", "@Scheduled(fixedDelay = 1) private")))
                .isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("@Poll private", "@PostConstruct private"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("@Poll private", "private"))).containsExactly(4, 6);
    }

    @Test
    public void frameworkMetadataIsDifferentFromAnOrdinaryStringLiteral() {
        String source = """
                @Entity class Order {
                    private String number;
                    private static String unused;
                    private void init() {}
                }
                class Config {
                    @Bean(initMethod = "init") public Order order() { return new Order(); }
                    @MethodSource("cases") public void test() {}
                    private static Stream<String> cases() { return Stream.empty(); }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(3);
    }

    @Test
    public void aDormantPipelineAndAnUnreachableBranchDoNotReadTheField() {
        String source = """
                class Work {
                    private int state;
                    public void run(List<Integer> data) {
                        if (false) { consume(state); }
                        data.stream().map(x -> x + state);
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(2);
        assertThat(RuleTests.lines(rule, source.replace("x + state);", "x + state).toList();"))).isEmpty();
    }

    @Test
    public void publicOverloadAndAnUnrelatedCallerDoNotReachAPrivateOverload() {
        String source = """
                class First {
                    private void save(int value) { consume(value); }
                    public void save(String value) { consume(value); }
                    public void run() { save("data"); }
                }
                class Second extends Base {
                    public void run() { save(5); }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(2);
        assertThat(RuleTests.lines(rule, source.replace("save(\"data\")", "save(7)"))).isEmpty();
    }

    @Test
    public void aPatternVariableCanHideAFieldInsideTheTrueBranch() {
        String source = """
                class Work {
                    private String label;
                    public void run(Object value) {
                        if (value instanceof String label && !label.isEmpty()) { consume(label); }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(2);
        assertThat(RuleTests.lines(rule, source.replace("consume(label)", "consume(this.label)"))).isEmpty();
    }

    @Test
    public void lombokDoesNotGenerateGettersForNestedClassesOrStaticFields() {
        String source = """
                @Getter class Outer {
                    private int generated;
                    private static int unused;
                    class Nested { private int hidden; }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(3, 4);
    }
}

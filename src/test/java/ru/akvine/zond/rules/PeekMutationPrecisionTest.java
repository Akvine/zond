package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.streams.PeekWithSideEffectRule;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

public class PeekMutationPrecisionTest {
    private final PeekWithSideEffectRule rule = new PeekWithSideEffectRule();

    @Test
    public void aSizedCountCanSkipPeekButAFilterRequiresEvaluatingThePredicate() {
        List<Integer> observed = new ArrayList<>();
        long sized = IntStream.range(0, 3).peek(observed::add).count();
        assertThat(sized).isEqualTo(3);
        assertThat(observed).isEmpty();
        long filtered = IntStream.range(0, 3).filter(i -> i != 1).peek(observed::add).count();
        assertThat(filtered).isEqualTo(2);
        assertThat(observed).containsExactly(0, 2);
        List<Violation> findings = RuleTests.check(rule, """
                import java.util.*;
                import java.util.stream.*;
                class Counter {
                    public void test(List<Integer> items, List<Integer> observed) {
                        items.stream().peek(observed::add).count();
                        items.stream().filter(x -> x != 1).peek(observed::add).count();
                        items.stream().peek(observed::add).filter(x -> x != 1).count();
                        items.stream().peek(observed::add).findFirst();
                    }
                }
                """);
        assertThat(findings).hasSize(4);
        assertThat(findings.get(0).message()).contains("без выполнения");
        assertThat(findings.get(1).message()).doesNotContain("без выполнения");
        assertThat(findings.get(2).message()).doesNotContain("без выполнения");
        assertThat(findings.get(3).message()).contains("findFirst");
    }

    @Test
    public void isolatesLocalVariablesFreshContainersAndUnusedCallbacks() {
        String source = """
                import java.util.*;
                import java.util.function.*;
                class Changes {
                    public void process(List<String> rows, List<String> seen, int[] shared) {
                        rows.stream().peek(x -> { int local = 0; local++; }).toList();
                        rows.stream().peek(x -> { int[] a = {0}; int[] b = a; b[0]++; }).toList();
                        rows.stream().peek(x -> { int[] b = shared; b[0]++; }).toList();
                        rows.stream().peek(x -> new ArrayList<String>().add(x)).toList();
                        rows.stream().peek(x -> new StringBuilder().append(x)).toList();
                        rows.stream().peek(x -> { List<String> a = new ArrayList<>(); a.add(x); }).toList();
                        rows.stream().peek(x -> { List<String> a = seen; a.add(x); }).toList();
                        rows.stream().peek(x -> { Runnable future = () -> seen.add(x); }).toList();
                        rows.stream().peek(x -> { Runnable now = () -> seen.add(x); now.run(); }).toList();
                        rows.stream().peek(x -> { Consumer<String> action = seen::add; action.accept(x); }).toList();
                        rows.stream().peek(x -> { if (false) { seen.add(x); } }).toList();
                        rows.stream().peek(x -> Arrays.fill(shared, 1)).toList();
                        rows.stream().peek(x -> Arrays.fill(new int[1], 1)).toList();
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(7, 11, 13, 14, 16);
    }

    @Test
    public void followsAReceiverAndFlagsToOtherSourceFilesWithOptionalSteps() {
        Map<String, String> sources = Map.of("Row.java", """
                public class Row {
                    private boolean changed;
                    public void setIgnored(boolean ignored) {}
                    public void touch() { changed = true; }
                    public void setActive(boolean active) { changed = active; }
                }
                """, "Audit.java", """
                import java.util.*;
                import java.util.function.*;
                public class Audit {
                    public void act(Row r, boolean enabled) { if (enabled) { r.touch(); } }
                    public void process(List<Row> rows) {
                        Consumer<Row> callback = Row::touch;
                        rows.stream().peek(callback).toList();
                        rows.stream().peek(r -> r.setIgnored(true)).toList();
                        rows.stream().peek(r -> r.setActive(true)).toList();
                        rows.stream().peek(r -> act(r, false)).toList();
                        rows.stream().peek(r -> act(r, true)).toList();
                        rows.stream().peek(r -> act(new Row(), true)).toList();
                    }
                }
                """);
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        List<Violation> findings = RuleTests.checkProject(rule, sources);
        assertThat(findings).extracting(Violation::line).containsExactly(7, 9, 11);
        assertThat(findings.getLast().steps()).extracting(step -> step.file().getFileName().toString())
                .containsExactly("Audit.java", "Row.java");
        assertThat(findings.getLast().steps()).extracting(Violation.Step::line).containsExactly(11, 4);
    }

    @Test
    public void doesNotQuoteTheCallbackOrReportUnrelatedPeekMethods() {
        List<Violation> findings = RuleTests.check(rule, """
                import java.util.*;
                import java.util.function.*;
                class Queue {
                    public void peek(Consumer<String> inspect) { inspect.accept("unit"); }
                    public void inspect(Queue queue, List<String> values, List<String> output) {
                        queue.peek(output::add);
                        values.stream().peek(x -> output.add("unit-marker-123")).toList();
                    }
                }
                """);
        assertThat(findings).extracting(Violation::line).containsExactly(7);
        assertThat(findings.getFirst().message()).doesNotContain("unit-marker-123");
    }

    @Test
    public void followsObjectConstructionAndSkipsUnusedNestedPipelines() {
        List<Violation> findings = RuleTests.check(rule, """
                import java.util.*;
                import java.util.stream.*;
                class Mutation {
                    public static class Item {
                        public int value;
                        public void mark() { value++; }
                    }
                    public static class Edit {
                        public Edit(Item item) { item.mark(); }
                        public Edit(Item item, boolean local) { Item copy = new Item(); copy.mark(); }
                    }
                    public void check(List<Item> items) {
                        items.stream().peek(x -> new Edit(x)).toList();
                        items.stream().peek(x -> new Edit(x, true)).toList();
                        items.stream().peek(x -> { Stream<Item> pending = Stream.of(x).map(y -> {
                            y.mark();
                            return y;
                        }); }).toList();
                        items.stream().peek(x -> Stream.of(x).map(y -> {
                            y.mark();
                            return y;
                        }).toList()).toList();
                    }
                }
                """);
        assertThat(findings).extracting(Violation::line).containsExactly(13, 19);
    }

    @Test
    public void tracesTheChosenConsumerButDoesNotInvokeAnUnusedFactory() {
        List<Integer> lines = RuleTests.lines(rule, """
                import java.util.function.*;
                import java.util.stream.*;
                class Factory {
                    public static class Item {
                        public int status;
                        public void mark() { status++; }
                        public void inspect() {}
                    }
                    public static class Edit { public Edit(Item row) { row.mark(); } }
                    public static Consumer<Item> choose(boolean edit) {
                        return edit ? Item::mark : Item::inspect;
                    }
                    public void check(Item row) {
                        Stream.of(row).peek(choose(true)).toList();
                        Stream.of(row).peek(choose(false)).toList();
                        Stream.of(row).peek(choose(false).andThen(choose(true))).toList();
                        Stream.of(row).peek(x -> choose(false).accept(x)).toList();
                        Stream.of(row).peek(x -> choose(true).accept(x)).toList();
                        Stream.of(row).peek(x -> choose(true)).toList();
                        Stream.of(row).peek(Edit::new).toList();
                    }
                }
                """);
        assertThat(lines).containsExactly(14, 16, 18, 20);
    }

    @Test
    public void distinguishesContainerCopiesFromSharedElementsAndCaptures() {
        List<Integer> lines = RuleTests.lines(rule, """
                import java.util.*;
                class Item {
                    public int[] cells = {0};
                    public Item[] nested;
                    public int value;
                    public void check(List<Item> items, List<Item> result) {
                        items.stream().peek(x -> x.cells.clone()[0]++).toList();
                        items.stream().peek(x -> x.nested.clone()[0].value++).toList();
                        items.stream().peek(x -> Arrays.fill(Arrays.copyOfRange(x.cells, 0, 1), 0)).toList();
                        items.stream().peek(x -> Arrays.fill(x.cells, 0)).toList();
                        items.stream().peek(x -> new Item().cells[0]++).toList();
                        items.stream().peek(x -> { List<Item> own = new ArrayList<>(); List.of(x).forEach(y -> own.add(y)); }).toList();
                        items.stream().peek(x -> { List<Item> target = result; List.of(x).forEach(y -> target.add(y)); }).toList();
                    }
                }
                """);
        assertThat(lines).containsExactly(8, 10, 13);
    }

    @Test
    public void checksTheDeclaredPipelineAndUnderstandsSizedSlices() {
        List<Violation> findings = RuleTests.check(rule, """
                import java.util.*;
                import java.util.function.*;
                class Channel {
                    public Channel stream() { return this; }
                    public void peek(Consumer<String> inspect) { inspect.accept("unit"); }
                    public void test(List<String> users, List<String> seen) {
                        this.stream().peek(seen::add);
                        users.stream()
                            .peek(seen::add)
                            .skip(1).limit(2).count();
                        users.stream().peek(seen::add).filter(Objects::nonNull).limit(3).count();
                    }
                }
                """);
        assertThat(findings).extracting(Violation::line).containsExactly(9, 11);
        assertThat(findings.getFirst().message()).contains("без выполнения");
        assertThat(findings.getLast().message()).contains("ограничен");
    }
}

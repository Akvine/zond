package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.CollectionModificationInForEachRule;
import ru.akvine.zond.rules.logical.EnumerationWithoutElementsRule;
import ru.akvine.zond.rules.logical.IteratorInvalidatedByWriteRule;
import ru.akvine.zond.rules.logical.IteratorMutationStateRule;
import ru.akvine.zond.rules.logical.IteratorNextWithoutHasNextRule;
import ru.akvine.zond.rules.logical.IteratorPreviousWithoutCheckRule;
import ru.akvine.zond.rules.logical.ListIteratorStartIndexRule;
import ru.akvine.zond.rules.logical.RestartedIteratorLoopRule;
import ru.akvine.zond.rules.logical.UnsupportedIteratorMutationRule;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.ListIterator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class IteratorPrecisionTest {
    private final IteratorNextWithoutHasNextRule forward = new IteratorNextWithoutHasNextRule();

    @Test
    public void aPositiveCheckIsConsumedOnlyByTheSameIterator() {
        String code = """
                import java.util.*;
                class Cart {
                    public void drain(Iterator<String> first, Iterator<String> second) {
                        Iterator<String> alias = first;
                        if (first.hasNext()) {
                            alias.next();
                            first.next();
                            if (first.hasNext()) { first.next(); }
                        }
                        if (!second.hasNext()) { second.next(); }
                    }
                    public void pairs(Iterator<String> input) {
                        while (input.hasNext()) {
                            input.next();
                            input.next();
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(forward, code)).containsExactly(7, 10, 15);
    }

    @Test
    public void collectionSizeGuardsCoverMapViewsAndRecognizeTheirPolarity() {
        String code = """
                import java.util.*;
                class Ledger {
                    public void read(Map<String,Integer> index, List<String> users) {
                        Iterator<Integer> cursor = index.values().iterator();
                        if (0 < index.size()) { cursor.next(); }
                        if (index.isEmpty()) { index.keySet().iterator().next(); }
                        if (users.size() >= 0) { users.iterator().next(); }
                        if (users.size() < 1) { return; }
                        users.iterator().next();
                    }
                }
                """;
        assertThat(RuleTests.lines(forward, code)).containsExactly(6, 7);
    }

    @Test
    public void listIteratorMaintainsTwoDirectionsAndAnInclusiveInitialPosition() {
        ScanContext context = sample("""
                import java.util.*;
                class Basket {
                    public void read() {
                        List<String> lines = List.of("A", "B");
                        ListIterator<String> it = lines.listIterator(2);
                        it.previous();
                        it.next();
                        it.next();
                        ListIterator<String> other = lines.listIterator(0);
                        other.previous();
                        lines.listIterator(3);
                        lines.listIterator(-1);
                    }
                }
                """);
        assertThat(forward.check(context.sources().getFirst())).extracting(Violation::line).containsExactly(8);
        assertThat(new IteratorPreviousWithoutCheckRule().checkContext(context)).extracting(Violation::line).containsExactly(10);
        assertThat(new ListIteratorStartIndexRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(11, 12);
    }

    @Test
    public void mutationsMatchTheJdkContract() {
        ListIterator<String> fixed = Arrays.asList("line").listIterator();
        assertThatThrownBy(fixed::remove).isInstanceOf(IllegalStateException.class);
        fixed.next();
        fixed.set("changed");
        assertThatThrownBy(fixed::remove).isInstanceOf(UnsupportedOperationException.class);
        ScanContext context = sample("""
                import java.util.*;
                import java.util.concurrent.*;
                class Lines {
                    public void change() {
                        ListIterator<String> fixed = Arrays.asList("A").listIterator();
                        fixed.next();
                        fixed.set("B");
                        fixed.remove();
                        ListIterator<String> items = new ArrayList<>(List.of("a")).listIterator();
                        items.next();
                        items.set("C");
                        items.set("D");
                        items.add("E");
                        items.set("F");
                        Iterator<String> copy = new CopyOnWriteArrayList<>(List.of("1")).iterator();
                        copy.next();
                        copy.remove();
                        Iterator<String> list = new LinkedList<>(List.of("1")).iterator();
                        list.next();
                        list.remove();
                        list.remove();
                    }
                }
                """);
        assertThat(new IteratorMutationStateRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(14, 21);
        assertThat(new UnsupportedIteratorMutationRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(8, 17);
        assertThat(forward.check(context.sources().getFirst())).isEmpty();
    }

    @Test
    public void structuralChangeMaySilentlyStopTraversal() {
        List<String> list = new LinkedList<>(List.of("A", "B", "C", "D"));
        List<String> visited = new ArrayList<>();
        for (String line : list) {
            visited.add(line);
            list.clear();
        }
        assertThat(visited).containsExactly("A");
        String code = """
                import java.util.*;
                import java.util.concurrent.*;
                class Ledger {
                    public void wipe() {
                        List<String> values = new LinkedList<>(List.of("A", "B", "C", "D"));
                        List<String> alias = values;
                        for (String line : values) { alias.clear(); }
                        List<String> snapshot = new CopyOnWriteArrayList<>(List.of("A", "B"));
                        List<String> other = snapshot;
                        for (String line : other) { snapshot.clear(); }
                        for (String line : values) { alias.clear(); break; }
                    }
                }
                """;
        assertThat(RuleTests.lines(new CollectionModificationInForEachRule(), code)).containsExactly(7);
    }

    @Test
    public void structuralWriteInvalidatesIteratorButReplacementAndSnapshotDoNot() {
        ScanContext context = sample("""
                import java.util.*;
                import java.util.concurrent.*;
                class Orders {
                    public void change() {
                        List<String> lines = new ArrayList<>(List.of("A", "B"));
                        List<String> copy = lines;
                        Iterator<String> cursor = copy.iterator();
                        lines.set(0,"ok");
                        cursor.next();
                        lines.remove("B");
                        cursor.next();
                        List<String> snapshot = new CopyOnWriteArrayList<>(List.of("ok"));
                        Iterator<String> stable = snapshot.iterator();
                        snapshot.clear();
                        stable.next();
                    }
                }
                """);
        assertThat(new IteratorInvalidatedByWriteRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(11);
        assertThat(forward.check(context.sources().getFirst())).isEmpty();
    }

    @Test
    public void checksEnumerationWithoutConfusingDatabaseCursorsOrCustomClasses() {
        ScanContext context = sample("""
                import java.util.*;
                import java.sql.ResultSet;
                class Orders {
                    public void read(Enumeration<String> names, ResultSet rs, Scanner scanner) throws Exception {
                        if (names.hasMoreElements()) { names.nextElement(); names.nextElement(); }
                        if (rs.next()) { rs.getString(1); }
                        rs.previous();
                        scanner.next();
                    }
                }
                """);
        assertThat(new EnumerationWithoutElementsRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(5);
        assertThat(forward.check(context.sources().getFirst())).isEmpty();
        assertThat(new IteratorPreviousWithoutCheckRule().checkContext(context)).isEmpty();
    }

    @Test
    public void aFreshIteratorDoesNotAdvanceTheCondition() {
        ScanContext context = sample("""
                import java.util.*;
                class Tasks {
                    public void read(List<String> items) {
                        while (items.iterator().hasNext()) { items.iterator().next(); }
                        while (items.iterator().hasNext()) { items.remove(items.iterator().next()); }
                        while (items.iterator().hasNext()) { items.iterator().next(); break; }
                    }
                }
                """);
        assertThat(new RestartedIteratorLoopRule().checkContext(context)).extracting(Violation::line).containsExactly(4);
        assertThat(forward.check(context.sources().getFirst())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ArrayList", "LinkedList"})
    public void iteratorStartsAtEndAndASecondWriterCanInvalidateIt(String type) {
        ScanContext context = sample("""
                import java.util.*;
                class Cart {
                    public void change() {
                        List<String> rows = new %s<>(List.of("A", "B"));
                        List<String> alias = rows;
                        ListIterator<String> tail = rows.listIterator(alias.size());
                        tail.previous();
                        tail.previous();
                        ListIterator<String> writer = rows.listIterator();
                        Iterator<String> reader = alias.iterator();
                        writer.next();
                        writer.set("C");
                        reader.next();
                        writer.remove();
                        reader.next();
                        writer.next();
                    }
                }
                """.formatted(type));
        assertThat(new IteratorInvalidatedByWriteRule().checkContext(context)).extracting(Violation::line)
                .containsExactly(15);
        assertThat(new IteratorPreviousWithoutCheckRule().checkContext(context)).isEmpty();
        assertThat(forward.check(context.sources().getFirst())).isEmpty();
    }

    @Test
    public void iteratorAfterExplicitInsertAndGuardedTailHasKnownElements() {
        String code = """
                import java.util.*;
                class Cart {
                    public void change(List<String> existing) {
                        List<String> rows = new ArrayList<>();
                        rows.add("first");
                        rows.iterator().next();
                        ListIterator<String> end = existing.listIterator(existing.size());
                        if (!existing.isEmpty()) { end.previous(); }
                    }
                }
                """;
        assertThat(RuleTests.lines(forward, code)).isEmpty();
        assertThat(RuleTests.lines(new IteratorPreviousWithoutCheckRule(), code)).isEmpty();
    }

    @Test
    public void fieldsAndRecordAccessorsAreIdentifiedByObjectAndPath() {
        String code = """
                import java.util.*;
                record Page(Map<String, Integer> items) {}
                class Query {
                    public List<Integer> ids;
                    public void select(Page first, Page second, Query query, Query other) {
                        if (first.items().size() == 1) {
                            first.items().entrySet().iterator().next();
                            second.items().keySet().iterator().next();
                            first.items().clear();
                            first.items().keySet().iterator().next();
                        }
                        if (!query.ids.isEmpty()) {
                            query.ids.iterator().next();
                            other.ids.iterator().next();
                            query.ids = List.of();
                            query.ids.iterator().next();
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(forward, code)).containsExactly(8, 10, 14, 16);
    }

    @Test
    public void stableGettersAndLocalPredicatesDoNotCoverChangingResults() {
        String code = """
                import java.util.*;
                final class Ledger {
                    private final Map<String, Integer> totals = new HashMap<>();
                    public Map<String, Integer> entries() { return totals; }
                    public Collection<Integer> refresh() { return new LinkedList<>(); }
                    private static boolean present(Ledger book) {
                        if (book.entries().isEmpty() || book.entries().size() > 5) { return false; }
                        return true;
                    }
                    private static boolean changed(Ledger book) {
                        if (book.entries().isEmpty()) { return false; }
                        book.entries().clear();
                        return true;
                    }
                    public void run(Ledger a, Ledger b) {
                        if (!a.entries().isEmpty()) { a.entries().keySet().iterator().next(); }
                        if (!a.refresh().isEmpty()) { a.refresh().iterator().next(); }
                        if (present(a)) { a.entries().keySet().iterator().next(); }
                        if (present(a)) { b.entries().keySet().iterator().next(); }
                        if (changed(a)) { a.entries().keySet().iterator().next(); }
                    }
                }
                """;
        assertThat(RuleTests.lines(forward, code)).containsExactly(17, 19, 20);
    }

    @Test
    public void streamMaterializationIsDirectionalAndCannotSurviveSourceClear() {
        String code = """
                import java.util.*;
                class Cart {
                    public void run(List<String> rows, List<String> others) {
                        List<String> distinct = rows.stream().map(String::trim).distinct().toList();
                        if (distinct.size() == 1) { rows.iterator().next(); }
                        if (!distinct.isEmpty()) { others.iterator().next(); }
                        if (!rows.isEmpty()) { rows.stream().filter(String::isBlank).toList().iterator().next(); }
                        rows.clear();
                        if (!distinct.isEmpty()) { rows.iterator().next(); }
                    }
                }
                """;
        assertThat(RuleTests.lines(forward, code)).containsExactly(6, 7, 9);
    }

    @Test
    public void insertionMustReachTheCursorOnEveryOtherwiseEmptyPath() {
        String code = """
                import java.util.*;
                class Cart {
                    public void run(Set<String> names, Set<String> tags, boolean add) {
                        if (names.isEmpty()) { names.add("guest"); }
                        names.iterator().next();
                        if (tags.isEmpty() && add) { tags.add("new"); }
                        tags.iterator().next();
                        tags.add("all");
                        tags.iterator().next();
                        tags.clear();
                        tags.iterator().next();
                    }
                }
                """;
        assertThat(RuleTests.lines(forward, code)).containsExactly(7, 11);
    }
}

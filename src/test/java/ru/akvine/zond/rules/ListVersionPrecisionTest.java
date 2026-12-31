package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.CollectionModificationInForEachRule;
import ru.akvine.zond.rules.logical.CollectionViewRule;
import ru.akvine.zond.rules.logical.IteratorInvalidatedByWriteRule;
import ru.akvine.zond.rules.logical.IteratorNextWithoutHasNextRule;

import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Vector;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class ListVersionPrecisionTest {
    private static final String SETUP = """
            import java.util.*;
            import java.util.stream.*;
            import java.util.concurrent.*;
            import java.util.function.*;
            import static java.util.Collections.sort;
            class Report {
                public Object check(boolean enabled) {
                    List<Integer> input=IntStream.rangeClosed(1,48).boxed().toList();
                    List<Integer> rows=%s;
                    List<Integer> alias=rows;
                    List<Integer> head=rows.subList(1,19);
                    %s
                }
            }
            """;
    private static final String ARRAY = "new ArrayList<>(input)";
    private static final String LINKED = "new LinkedList<>(input)";
    private static final String SNAPSHOT = "new CopyOnWriteArrayList<>(input)";
    private final CollectionViewRule slices = new CollectionViewRule();
    private final IteratorInvalidatedByWriteRule cursors = new IteratorInvalidatedByWriteRule();

    public List<Violation> read(String construction, String code) {
        return RuleTests.check(slices, SETUP.formatted(construction, code));
    }

    public List<Violation> stale(String construction, String edit) {
        String body = "Iterator<Integer> cursor=rows.iterator();" + edit + "return cursor.next();";
        return cursors.checkContext(sample(SETUP.formatted(construction, body)));
    }

    @Test
    public void sortingTheRootDependsOnItsImplementation() {
        List<Integer> items = List.of(3, 1, 2);
        List<Integer> array = new ArrayList<>(items);
        List<Integer> linked = new LinkedList<>(items);
        List<Integer> a = array.subList(0, 2);
        List<Integer> b = linked.subList(0, 2);
        array.sort(null);
        linked.sort(null);
        assertThatThrownBy(a::size).isInstanceOf(ConcurrentModificationException.class);
        assertThat(b).containsExactly(1, 2);
        assertThat(read(ARRAY, "sort(rows);return head.size();")).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("без изменения размера"));
        assertThat(read(LINKED, "sort(rows);return head.size();")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"rows.sort(null);","alias.replaceAll(x->x);","sort(rows);",
            "Collections.sort(alias,Comparator.reverseOrder());","rows.addAll(List.of());"})
    public void checksVersionChangesEvenWithoutResizing(String edit) {
        for (String type : List.of(ARRAY,"new Vector<>(input)","Collections.checkedList(new ArrayList<>(input),Integer.class)",
                "Collections.synchronizedList(new ArrayList<>(input))")) {
            assertThat(read(type, edit + "return head.size();")).hasSize(1);
            assertThat(stale(type, edit)).hasSize(1);
        }
        assertThat(read(LINKED, edit + "return head.size();")).isEmpty();
        assertThat(stale(LINKED, edit)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"rows.removeIf(i->false);","rows.removeAll(List.of());","rows.retainAll(input);",
            "rows.remove(Integer.valueOf(-2));","rows.set(2,42);","Collections.reverse(rows);"})
    public void doesNotInventStructuralChanges(String edit) {
        assertThat(read(ARRAY, edit + "return head.size();")).isEmpty();
        assertThat(stale(ARRAY, edit)).isEmpty();
    }

    @Test
    public void previousInsertInvalidatesTheProofOfAbsence() {
        String code = """
                import java.util.*;
                class Report {
                    public Object check() {
                        List<String> rows=new ArrayList<>(List.of("a","b","c"));
                        rows.add("token-private");
                        List<String> head=rows.subList(0,2);
                        rows.remove("token-private");
                        return head.size();
                    }
                }
                """;
        assertThat(RuleTests.check(slices, code)).singleElement().satisfies(issue ->
                assertThat(issue.message()).doesNotContain("token-private"));
        assertThat(RuleTests.check(slices, code.replace("rows.add(\"token-private\");",""))).isEmpty();
    }

    @Test
    public void copyOnWriteKeepsTheIteratorSnapshotButNotItsSlice() {
        CopyOnWriteArrayList<Integer> rows = new CopyOnWriteArrayList<>(List.of(1,2,3));
        List<Integer> head = rows.subList(0, 2);
        Iterator<Integer> cursor = rows.iterator();
        rows.set(0, 20);
        assertThat(cursor.next()).isEqualTo(1);
        assertThatThrownBy(head::size).isInstanceOf(ConcurrentModificationException.class);
        assertThat(read(SNAPSHOT,"alias.set(0,20);return head.get(0);")).hasSize(1);
        assertThat(read(SNAPSHOT,"alias.set(0,alias.get(0));return head.size();")).isEmpty();
        assertThat(stale(SNAPSHOT,"alias.clear();")).isEmpty();
        assertThat(read(SNAPSHOT,"head.subList(0,1).clear();return head.size();")).hasSize(1);
    }

    @Test
    public void distinguishesChildParentAndTwoSiblingSlices() {
        assertThat(read(ARRAY,"head.subList(0,1).clear();return head.size();")).isEmpty();
        assertThat(read(ARRAY,"rows.subList(1,19).clear();return head.size();")).hasSize(1);
        assertThat(read(ARRAY,"List<Integer> part=head.subList(0,2);head.sort(null);return part.size();")).isEmpty();
        assertThat(read(ARRAY,"List<Integer> part=head.subList(0,2);head.clear();return part.size();")).hasSize(1);
        assertThat(read(ARRAY,"List<Integer> visible=Collections.unmodifiableList(head);"
                + "rows.listIterator().add(3);return visible.isEmpty();")).hasSize(1);
        assertThat(read(ARRAY,"List<Integer> visible=Collections.unmodifiableList(head);"
                + "head.clear();return visible.isEmpty();")).isEmpty();
    }

    @Test
    public void onlyActualAccessToTheStaleVersionCounts() {
        assertThat(read(ARRAY, "if(enabled){rows.clear();}if(!enabled){return head.size();}return 0;")).isEmpty();
        assertThat(read(ARRAY, "if(enabled){rows.clear();}if(enabled){return head.size();}return 0;")).hasSize(1);
        assertThat(read(ARRAY, "rows.clear();return head==input;")).isEmpty();
        assertThat(read(ARRAY, "rows.clear();return Objects.nonNull(head);")).isEmpty();
        assertThat(read(ARRAY, "List<Integer> saved=head;head=input;rows.clear();return saved;")).hasSize(1);
        assertThat(read(ARRAY, "rows.clear();head=input;return head;")).isEmpty();
        assertThat(read(ARRAY, "rows=input;alias.clear();return head;")).hasSize(1);
        assertThat(read(ARRAY, "rows=new ArrayList<>();rows.clear();return head;")).isEmpty();
        assertThat(read(ARRAY, "Runnable r=()->rows.clear();return head;")).isEmpty();
        assertThat(read(ARRAY, "Runnable r=()->rows.clear();r.run();return head;")).hasSize(1);
    }

    @Test
    public void emptyAbstractSubListChecksBoundsBeforeTheUnderlyingIterator() {
        for (List<Integer> rows : List.of(new LinkedList<>(List.of(1,2,3)), new Vector<>(List.of(1,2,3)))) {
            List<Integer> portion = rows.subList(0, 2);
            Iterator<Integer> cursor = portion.iterator();
            portion.clear();
            assertThatThrownBy(cursor::next).isInstanceOf(NoSuchElementException.class);
        }
        String body = "Iterator<Integer> cursor=head.iterator();head.clear();return cursor.next();";
        assertThat(cursors.checkContext(sample(SETUP.formatted(LINKED, body)))).isEmpty();
        assertThat(RuleTests.check(new IteratorNextWithoutHasNextRule(), SETUP.formatted(LINKED, body))).hasSize(1);
        assertThat(cursors.checkContext(sample(SETUP.formatted(ARRAY, body)))).hasSize(1);
        String guarded = body.replace("return cursor.next();","if(cursor.hasNext()){return cursor.next();}return 0;");
        assertThat(RuleTests.check(new IteratorNextWithoutHasNextRule(), SETUP.formatted(LINKED, guarded))).isEmpty();
    }

    @Test
    public void followsDelegatesWithTheActualArgumentAndBooleanBranch() {
        String operations = """
                import java.util.List;
                class Changes {
                    public static void apply(List<Integer> input,boolean enable) {
                        if (enable) {
                            input.sort(null);
                        }
                    }
                    public static void wrap(List<Integer> values,boolean active) {
                        apply(values,active);
                    }
                }
                """;
        String caller = SETUP.formatted(ARRAY,"Changes.wrap(alias,true);return head.size();");
        slices.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths","true")));
        assertThat(RuleTests.checkProject(slices, Map.of("Report.java",caller,"Changes.java",operations)))
                .singleElement().satisfies(issue -> assertThat(issue.steps()).hasSize(4));
        for (String change : List.of("input,true","alias,false")) {
            Map<String,String> safe = Map.of("Report.java",caller.replace("alias,true",change),"Changes.java",operations);
            assertThat(RuleTests.checkProject(slices,safe)).isEmpty();
        }
        String loop = caller.replace("Changes.wrap(alias,true);", "for(Integer row:rows){Changes.wrap(alias,true);}");
        assertThat(RuleTests.checkProject(new CollectionModificationInForEachRule(),
                Map.of("Report.java",loop,"Changes.java",operations))).hasSize(1);
    }
}

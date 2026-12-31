package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.SortForSingleElementRule;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ExtremumSortPrecisionTest {
    private static final String SETUP = """
            import java.util.*;
            import java.util.stream.*;
            import java.util.function.*;
            import static java.util.Collections.sort;
            class Report {
                List<Integer> saved;
                public Object calculate(List<Integer> input,Integer[] source,int lo,int hi){
                    %s
                }
                public void expose(List<Integer> values){
                    saved=values;
                }
            }
            """;
    private static final String LOCAL = "List<Integer> rows=new ArrayList<>(input);";
    private static final String FIRST = "sort(rows); return rows.get(0);";
    private final SortForSingleElementRule rule = new SortForSingleElementRule();

    public List<Violation> scan(String body) {
        return RuleTests.check(rule, SETUP.formatted(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "new LinkedList<>(input)", "new ArrayList<>(input)",
            "Collections.synchronizedList(new ArrayList<>(input))",
            "Collections.checkedList(new ArrayList<>(input),Integer.class)",
            "Arrays.asList(input.toArray(Integer[]::new))",
            "input.stream().collect(Collectors.toCollection(ArrayList::new))",
            "input.stream().collect(Collectors.toList())"
    })
    public void recognizesIndependentCollections(String expression) {
        String body = "List<Integer> values=" + expression + ";List<Integer> rows=values;" + FIRST;
        assertThat(scan(body)).singleElement().satisfies(issue -> assertThat(issue.message()).contains("Collections.min"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Object other=new ArrayList<>(rows);", "Object other=List.copyOf(rows);",
            "Object[] other=rows.toArray();", "long other=rows.stream().filter(n->n>0).count();",
            "List<Integer> other=rows.stream().toList();"
    })
    public void earlierCopyCannotObserveTheReordering(String snapshot) {
        assertThat(scan(LOCAL + snapshot + "rows.sort(null);return List.of(other,rows.iterator().next());")).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "List<Integer> rows=input;", "List<Integer> rows=input.subList(lo,hi);",
            "List<Integer> rows=Arrays.asList(source);", "List<Integer> rows=Collections.synchronizedList(input);",
            LOCAL + "expose(rows);", LOCAL + "saved=rows;", LOCAL + "List<Integer> alias=rows;expose(alias);",
            LOCAL + "Supplier<List<Integer>> later=()->rows; saved=later.get();"
    })
    public void callerOrRetainedAliasCanObserveTheOrder(String start) {
        assertThat(scan(start + FIRST)).isEmpty();
    }

    @Test
    public void distinguishesACompletedTraversalFromAnOutstandingView() {
        assertThat(scan(LOCAL + "Stream<Integer> pending=rows.stream();sort(rows);"
                + "return List.of(rows.getFirst(),pending.toList());")).isEmpty();
        String pre = LOCAL + "List<Integer> view=Collections.unmodifiableList(rows);sort(rows);";
        assertThat(scan(pre + "return List.of(view,rows.getFirst());")).isEmpty();
        assertThat(scan(pre + "int last=view.size()-1;return view.get(last);")).hasSize(1);
        assertThat(scan(LOCAL + "rows.sort(null);return rows.stream().findFirst();")).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "source.clone()", "Arrays.copyOf(source,source.length)", "Arrays.copyOfRange(source,0,source.length)",
            "input.toArray(Integer[]::new)", "input.stream().toArray(Integer[]::new)"
    })
    public void usesTheActualHalfOpenRange(String copy) {
        String body = "Integer[] rows=" + copy + ";Integer[] x=rows;"
                + "java.util.Arrays.parallelSort(x,lo,hi);";
        assertThat(scan(body + "int last=hi-1;return rows[lo]+x[last];")).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("диапазон", "первого и последнего").doesNotContain("Collections.min"));
        for (String index : List.of("0","lo+1","hi","hi-2","x.length-1")) {
            assertThat(scan(body + "return rows[" + index + "];")).isEmpty();
        }
    }

    @Test
    public void rejectsBorrowedArraysAndDoesNotTreatWritesAsReads() {
        assertThat(scan("Integer[] rows=input.toArray(source); Arrays.sort(rows);return rows[0];")).isEmpty();
        assertThat(scan("Integer[] rows=source; Arrays.sort(rows);return rows[0];")).isEmpty();
        assertThat(scan("Integer[] rows=source.clone(); Arrays.sort(rows);rows[0]++;return rows[0];")).isEmpty();
        assertThat(scan("int[] rows={2,1}; Arrays.sort(rows);return rows[0];")).isEmpty();
    }

    @Test
    public void preservesTiesAndKeepsComparatorArgumentsOutOfTheReport() {
        List<String> rows = new ArrayList<>(List.of("aa","bb","a"));
        Comparator<String> bySize = Comparator.comparingInt(String::length);
        rows.sort(bySize);
        assertThat(rows.getLast()).isEqualTo("bb");
        assertThat(Collections.max(rows,bySize)).isEqualTo("aa");
        assertThat(scan(LOCAL + "rows.sort(Comparator.comparing(n->n+\"private-marker\"));return rows.getLast();"))
                .singleElement().satisfies(issue -> assertThat(issue.message())
                        .contains("последний", "компаратор").doesNotContain("private-marker"));
    }

    @Test
    public void ignoresProjectUtilitiesWithFamiliarNames() {
        String java = SETUP.formatted(LOCAL + "Arrays.sort(rows);return rows.get(0);")
                + "class Arrays {public static void sort(List<Integer> list){}}";
        assertThat(RuleTests.check(rule,java)).isEmpty();
    }
}

package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.DivisionBySizeRule;
import ru.akvine.zond.rules.logical.IteratorNextWithoutHasNextRule;

import static org.assertj.core.api.Assertions.assertThat;

public class NonEmptyInputPrecisionTest {
    private static final String WORK = """
            import java.util.*;
            class Indexer {
                public int run(List<Integer> source, int index) {
                    List<Integer> values = source.stream().distinct().toList();
                    if (values.isEmpty()) {
                        throw new IllegalArgumentException();
                    }
                    if (index < 0) {
                        return -1;
                    } else {
                        return position(index, values);
                    }
                }
                private int position(int index, List<Integer> pool) {
                    prepare(pool);
                    return index % pool.size();
                }
                private void prepare(List<Integer> data) { data.contains(0); }
            }
            """;
    private static final String ROTATION = """
            import java.util.*;
            class Rotation {
                private final List<String> items;
                private Iterator<String> cursor;
                public Rotation(List<String> input) {
                    if (input == null || input.isEmpty()) {
                        throw new IllegalArgumentException();
                    }
                    this.cursor = input.iterator();
                    this.items = List.copyOf(input);
                }
                public synchronized String pick() {
                    if (cursor.hasNext()) {
                        return cursor.next();
                    }
                    cursor = items.iterator();
                    return cursor.next();
                }
            }
            """;

    public static boolean divides(String code) {
        return !RuleTests.check(new DivisionBySizeRule(), code).isEmpty();
    }

    public static boolean unchecked(String code) {
        return !RuleTests.check(new IteratorNextWithoutHasNextRule(), code).isEmpty();
    }

    @Test
    public void establishedNonEmptyInputPassesThroughPrivateCall() {
        assertThat(divides(WORK)).isFalse();
        assertThat(divides(WORK.replace("index % pool.size()", "index / pool.size()"))).isFalse();
    }

    @Test
    public void variableGuardOnAllCallersSupportsReadOnlyInputs() {
        String source = WORK.replace("source.stream().distinct().toList()", "source").replace("prepare(pool);", "");
        assertThat(divides(source)).isFalse();
        assertThat(divides(source.replace("values.isEmpty()", "values.size() < 1"))).isFalse();
        assertThat(divides(source.replace("return -1;", "return position(index, values);")))
                .isFalse();
    }

    @Test
    public void oneUnguardedCallerKeepsTheWarning() {
        String body = "public int additional(List<Integer> data) { return position(1, data); }";
        assertThat(divides(WORK.replace("private void prepare", body + " private void prepare"))).isTrue();
        assertThat(divides(WORK.replace("private int position", "public int position"))).isTrue();
        assertThat(divides(WORK.replace("private int position", "@Scheduled private int position"))).isTrue();
    }

    @Test
    public void methodReferenceIsAnUnboundCaller() {
        String field = "BiFunction<Integer,List<Integer>,Integer> operation = this::position;";
        assertThat(divides(WORK.replace("private int position", field + " private int position"))).isTrue();
    }

    @Test
    public void guardMustBelongToThePassedList() {
        assertThat(divides(WORK.replace("position(index, values)", "position(index, source)"))).isTrue();
        assertThat(divides(WORK.replace("values.isEmpty()", "values.size() == 1"))).isTrue();
    }

    @Test
    public void clearedOrReplacedValuesLoseTheProof() {
        String source = WORK.replace("source.stream().distinct().toList()", "new ArrayList<>(source)")
                .replace("prepare(pool);", "");
        assertThat(divides(source.replace("return position", "values.clear(); return position"))).isTrue();
        assertThat(divides(source.replace("return index %", "pool.clear(); return index %"))).isTrue();
        assertThat(divides(source.replace("return index %", "List<Integer> alias = pool; alias.clear(); return index %")))
                .isTrue();
        assertThat(divides(WORK.replace("prepare(pool);", "pool = List.of();"))).isTrue();
    }

    @Test
    public void resetFromCheckedImmutableSnapshotHasAFirstElement() {
        assertThat(unchecked(ROTATION)).isFalse();
        assertThat(unchecked(ROTATION.replace("cursor = items.iterator()", "this.cursor = this.items.iterator()")
                .replace("return cursor.next()", "return this.cursor.next()"))).isFalse();
    }

    @Test
    public void localIteratorAndDirectReadCarryTheSameFact() {
        String local = ROTATION.replace("cursor = items.iterator();", "Iterator<String> fresh = items.iterator();")
                .replace("return cursor.next();\n    }", "return fresh.next();\n    }");
        assertThat(unchecked(local)).isFalse();
        assertThat(unchecked(local.replace("return fresh.next();", "fresh.next(); return fresh.next();"))).isTrue();
        assertThat(unchecked(local.replace("return fresh.next();", "return items.iterator().next();"))).isFalse();
    }

    @Test
    public void emptyOrMutableSourcesDoNotQualify() {
        assertThat(unchecked(ROTATION.replace("input == null || input.isEmpty()", "input == null"))).isTrue();
        assertThat(unchecked(ROTATION.replace("List.copyOf(input)", "input"))).isTrue();
        assertThat(unchecked(ROTATION.replace("List.copyOf(input)", "new ArrayList<>(input)"))).isTrue();
        assertThat(unchecked(ROTATION.replace("this.items =", "input.clear(); this.items ="))).isTrue();
        assertThat(unchecked(ROTATION.replace("private final List", "private List"))).isTrue();
    }

    @Test
    public void everyConstructorMustSupplyANonEmptyInput() {
        String branch = "public Rotation() { this.items = List.of(); cursor = items.iterator(); }";
        assertThat(unchecked(ROTATION.replace("public Rotation(List", branch + " public Rotation(List"))).isTrue();
    }

    @Test
    public void staleOrSharedCursorMustBeCheckedAgain() {
        assertThat(unchecked(ROTATION.replace("synchronized ", ""))).isTrue();
        assertThat(unchecked(ROTATION.replace("cursor = items.iterator();",
                "cursor = items.iterator(); cursor.next();"))).isTrue();
        assertThat(unchecked(ROTATION.replace("cursor = items.iterator();",
                "cursor = items.iterator(); consume(cursor);"))).isTrue();
        assertThat(unchecked(ROTATION.replace("public synchronized",
                "public void advance() { cursor.next(); } public synchronized"))).isTrue();
    }

    @Test
    public void repeatedArgumentMayBeMutatedUsingTheOtherParameter() {
        String source = WORK.replace("source.stream().distinct().toList()", "source")
                .replace("position(index, values)", "position(index, values, values)")
                .replace("List<Integer> pool)", "List<Integer> pool, List<Integer> other)")
                .replace("prepare(pool);", "other.clear();");
        assertThat(divides(source)).isTrue();
        String alias = source.replace("return position(index, values, values);",
                "List<Integer> same = values; return position(index, values, same);");
        assertThat(divides(alias)).isTrue();
    }

    @Test
    public void mutableValuePassedToAnotherCallMayChangeBeforeUse() {
        String source = WORK.replace("source.stream().distinct().toList()", "source")
                .replace("prepare(pool);", "")
                .replace("position(index, values)", "position(index, values, other(values))")
                .replace("List<Integer> pool)", "List<Integer> pool, int extra)")
                .replace("private void prepare", "private int other(List<Integer> data) { data.clear(); return 1; } private void prepare");
        assertThat(divides(source)).isTrue();
    }

    @Test
    public void aSharedCursorAccessedFromAnotherUnsynchronizedMethodLosesTheProof() {
        String source = ROTATION.replace("public synchronized",
                "public Iterator<String> escape() { return cursor; } public synchronized");
        assertThat(unchecked(source)).isTrue();
    }

    @Test
    public void distinctConstructorArgumentsCannotShareAnEmptinessTest() {
        String source = ROTATION.replace("List<String> input)", "List<String> input, List<String> other)")
                .replace("List.copyOf(input)", "List.copyOf(other)");
        assertThat(unchecked(source)).isTrue();
    }
}

package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.NullInCollectorRule;
import ru.akvine.zond.rules.logical.NullInImmutableCollectionRule;

import java.util.AbstractMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ArrayFactoryPrecisionTest {
    public static List<Integer> lines(Rule rule, String body) {
        String source = """
                import java.util.*;
                import java.util.stream.*;
                class Catalog {
                    public void build() {
                        %s
                    }
                }
                """.formatted(body);
        return RuleTests.lines(rule, source);
    }

    @Test
    public void verifiesOverloadSelectionOnTheJdk() {
        String[] data = {"ok", null};
        assertThatThrownBy(() -> List.of(data)).isInstanceOf(NullPointerException.class);
        assertThat(List.of((Object) data)).hasSize(1);
        assertThat(Set.<String[]>of(data)).hasSize(1);
        assertThat(List.of(new int[1])).hasSize(1);
        assertThatThrownBy(() -> List.of(new int[1][])).isInstanceOf(NullPointerException.class);
        assertThat(List.of(new int[1][2])).hasSize(1);
        assertThatThrownBy(() -> Stream.of(data).collect(Collectors.toUnmodifiableSet()))
                .isInstanceOf(NullPointerException.class);
        AbstractMap.SimpleEntry<Integer, Integer> entry = new AbstractMap.SimpleEntry<>(1, null);
        assertThatThrownBy(() -> Map.ofEntries(entry)).isInstanceOf(NullPointerException.class);
        entry.setValue(2);
        assertThat(Map.ofEntries(entry)).containsEntry(1, 2);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "String[] a = {\"x\", null}; List.of(a);",
            "Set.of(new Integer[] {1, null});",
            "List.of(new String[1]);",
            "Integer[] a = {1, 2}; Integer[] b = a; b[1] = null; Set.of(a);",
            "String[] a = {null}; List.of((Object[]) a);",
            "String[] a = {null}; Set.<Object>of(a);",
            "List.of(new int[3][]);",
            "String[][] a = new String[1][]; Set.of(a);",
            "Set.copyOf(Arrays.asList(new Integer[] {null}));",
            "Map.ofEntries(new Map.Entry[]{Map.entry(1, 2), null});",
            "Map.Entry[] e = new Map.Entry[3]; Map.ofEntries(e);",
            "Map.ofEntries(new AbstractMap.SimpleEntry<>(1, null));",
            "Map.ofEntries(new AbstractMap.SimpleImmutableEntry<>(null, 1));",
            "Map.Entry<Integer, Integer> e = new AbstractMap.SimpleEntry<>(1, null); Map.ofEntries(e);",
            "Map.ofEntries(new Map.Entry[] {new AbstractMap.SimpleImmutableEntry<>(null, 2)});"
    })
    public void rejectsOnlyTheElementsThatWillBeCopied(String body) {
        assertThat(lines(new NullInImmutableCollectionRule(), body)).containsExactly(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "String[] a = {null}; List.of((Object) a);",
            "String[] a = {null}; List.<String[]>of(a);",
            "String[] a = {null}; Set.of(a, new String[1]);",
            "String[] a = {null}; Object obj = a; List.of(obj);",
            "String[] a = {null}; String[] b = a; b[0] = \"ok\"; List.of(a);",
            "List.of(new int[1]);",
            "Set.of(new String[2][1]);",
            "Set.<Object[]>of(new int[1][]);",
            "Set.copyOf(Arrays.<String[]>asList(new String[] {null}));",
            "Map.Entry[] e = new Map.Entry[0]; Map.ofEntries(e);",
            "Map.ofEntries(new AbstractMap.SimpleEntry<>(1, 2));",
            "Map.Entry<Integer, Integer> e = new AbstractMap.SimpleEntry<>(1, null); e.setValue(2); Map.ofEntries(e);",
            "Map.of(new String[]{null}, new Object[]{null});",
            "class List { public static void of(Object[] a) {} } List.of(new String[]{null});",
            "class AbstractMap { public static class SimpleEntry<K,V> extends java.util.AbstractMap.SimpleEntry<K,String> " +
                    "{ public SimpleEntry(K key, V value) { super(key, \"ok\"); } } } " +
                    "Map.ofEntries(new AbstractMap.SimpleEntry<>(1, null));"
    })
    public void doesNotInspectTheInsideOfASingleElement(String body) {
        assertThat(lines(new NullInImmutableCollectionRule(), body)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Stream.of(new String[]{null})",
            "Stream.<Object>of(new String[]{null})",
            "Arrays.stream(new String[]{null, \"ok\"}, 0, 1)",
            "Arrays.asList(new String[]{null}).stream()",
            "Stream.of(new String[2][])"
    })
    public void followsTheArrayThroughStreamSources(String expression) {
        String suffix = ".collect(Collectors.toUnmodifiableList());";
        Rule rule = new NullInCollectorRule();
        assertThat(lines(rule, expression + suffix)).containsExactly(5);
        assertThat(lines(rule, expression + ".filter(Objects::nonNull)" + suffix)).isEmpty();
    }

    @Test
    public void preservesAForcedArrayElementAndExcludesTheUnselectedSlice() {
        String suffix = ".collect(Collectors.toUnmodifiableSet());";
        Rule rule = new NullInCollectorRule();
        assertThat(lines(rule, "Stream.<String[]>of(new String[]{null})" + suffix)).isEmpty();
        assertThat(lines(rule, "Arrays.stream(new String[]{null, \"ok\"}, 1, 2)" + suffix)).isEmpty();
    }
}

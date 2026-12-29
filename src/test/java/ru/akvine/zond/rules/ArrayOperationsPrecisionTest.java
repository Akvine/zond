package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;
import ru.akvine.zond.rules.logical.DivisionByZeroRule;
import ru.akvine.zond.rules.logical.NullInCollectorRule;
import ru.akvine.zond.rules.logical.NullInImmutableCollectionRule;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.ArrayFactoryPrecisionTest.lines;

public class ArrayOperationsPrecisionTest {
    @Test
    public void verifiesCopyOverlapAndBufferReuseWithTheJdk() {
        String[] data = {"A", null, "C", "D"};
        System.arraycopy(data, 0, data, 1, 3);
        assertThat(data).containsExactly("A", "A", null, "C");
        String[] larger = Arrays.copyOfRange(data, 3, 5);
        assertThat(larger).containsExactly("C", null);
        assertThat(List.of("X").toArray(data)).isSameAs(data).containsExactly("X", null, null, "C");
        String[] empty = new String[0];
        assertThat(List.of("X").toArray(empty)).isNotSameAs(empty).containsExactly("X");
        assertThat(Arrays.copyOf(new int[] {1}, 2)).containsExactly(1, 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "String[] a = {\"a\", \"b\"}; Arrays.fill(a, 1, 2, null);",
            "String[] a = {\"a\", \"b\"}; String[] b = a; Arrays.fill(b, null);",
            "String[] a = {\"a\", \"b\"}; System.arraycopy(new String[]{null}, 0, a, 1, 1);",
            "String[] b = {\"a\", \"b\"}; String[] a = Arrays.copyOf(b, 3);",
            "String[] a = Arrays.copyOfRange(new String[] {\"a\"}, 0, 2);",
            "String[] a = Arrays.copyOf(new String[]{\"a\"}, 2, String[].class);",
            "String[] b = {null}; String[] a = b.clone(); b[0] = \"ok\";",
            "String[] a = List.of(\"a\").toArray(new String[3]);",
            "String[] a = Stream.of(\"a\", null).toArray(String[]::new);",
            "String[] a = Arrays.asList(\"a\", null).toArray(String[]::new);",
            "String[] a = {\"a\", \"b\"}; Arrays.asList(a).set(1, null);",
            "String[] a = {\"a\", \"b\"}; List.of(\"a\").toArray(a);"
    })
    public void sharesElementFactsWithImmutableCollectionsAndCollectors(String prefix) {
        assertThat(lines(new NullInImmutableCollectionRule(), prefix + " List.of(a);")).containsExactly(5);
        assertThat(lines(new NullInCollectorRule(), prefix
                + " Arrays.stream(a).collect(Collectors.toUnmodifiableSet());")).containsExactly(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "String[] a = {\"a\", null}; Arrays.fill(a, 1, 2, \"b\");",
            "String[] a = {\"a\", \"b\"}; Arrays.fill(a, 1, 1, null);",
            "String[] a = {null, \"b\", \"c\"}; System.arraycopy(a, 1, a, 0, 2);",
            "String[] a = {\"a\", \"b\", null}; System.arraycopy(a, 0, a, 1, 2);",
            "String[] a = {\"a\", \"b\"}; String[] b = a.clone(); b[1] = null;",
            "String[] a = Arrays.copyOfRange(new String[]{null, \"ok\"}, 1, 2);",
            "String[] a = List.of(\"a\").toArray(new String[0]);",
            "String[] a = List.of(\"a\").toArray(String[]::new);",
            "String[] a = {\"a\", \"b\"}; List.of(\"a\", \"b\", \"c\").toArray(a);"
    })
    public void doesNotRetainOldElementsOrConfuseADetachedCopyWithItsSource(String prefix) {
        assertThat(lines(new NullInImmutableCollectionRule(), prefix + " List.of(a);")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "String[] a = {\"a\", \"b\"}; String[] b = List.of(\"x\").toArray(a); a[1].length();",
            "String[] a = {\"a\", \"b\"}; String[] b = List.of(\"x\").toArray(a); a[0] = null; b[0].length();",
            "String[] a = {\"a\", \"b\", null}; List.of(\"x\").toArray(a)[2].length();",
            "String[] a = {null}; a.clone()[0].length();",
            "Arrays.copyOf(new String[] {\"a\"}, 2)[1].length();",
            "Arrays.asList(\"x\", null).toArray()[1].hashCode();",
            "Arrays.asList(\"x\", null).toArray(String[]::new)[1].length();"
    })
    public void catchesDereferencesAfterTransferAndOnTemporaryArrays(String body) {
        assertThat(lines(new AlwaysNullDereferenceRule(), body)).containsExactly(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "int[] a = {1, 2}; Arrays.fill(a, 0); int x = 1 / a[1];",
            "int[] a = {1, 0, 2}; System.arraycopy(a, 0, a, 1, 2); int x = 1 / a[2];",
            "int x = 1 / Arrays.copyOf(new int[]{1}, 2)[1];",
            "long[] a = {1L, 0L}; long x = 1 / a.clone()[1];",
            "int x = 1 / (new int[3])[1];",
            "int x = 1 / new byte[]{1, 0}[1];"
    })
    public void alsoTracksNumericCells(String body) {
        assertThat(lines(new DivisionByZeroRule(), body)).containsExactly(5);
    }

    @Test
    public void invalidatesUnresolvedWritesInsteadOfClaimingThePreviousValue() {
        String body = "String[] a = {null}; int i = index(); Arrays.fill(a, i, 1, \"x\"); a[0].length();";
        assertThat(lines(new AlwaysNullDereferenceRule(), body)).isEmpty();
        assertThat(lines(new PossibleNullDereferenceRule(), body)).isEmpty();
    }

    @Test
    public void viewsObserveBulkWritesWhileCopiedCollectionsRetainTheirContents() {
        String prefix = "String[] a = {\"a\"}; List<String> view = Arrays.asList(a); "
                + "List<String> copy = List.copyOf(view); Arrays.fill(a, null); ";
        assertThat(lines(new NullInImmutableCollectionRule(), prefix + "List.copyOf(view);")).containsExactly(5);
        assertThat(lines(new NullInImmutableCollectionRule(), prefix + "List.copyOf(copy);")).isEmpty();
    }
}

package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.IndexOutOfBoundsRule;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ru.akvine.zond.rules.ArrayFactoryPrecisionTest.lines;

public class ArrayRangePrecisionTest {
    private static final String SETUP = "int[] a = {1, 2}; int[] b = {2, 1}; ";

    @Test
    public void verifiesEmptyIntervalsAndRangeExceptionsOnTheJdk() {
        int[] values = {1, 2};
        System.arraycopy(values, 2, values, 2, 0);
        assertThat(Arrays.copyOfRange(values, 2, 4)).containsExactly(0, 0);
        assertThatThrownBy(() -> System.arraycopy(values, 1, values, 1, Integer.MAX_VALUE))
                .isInstanceOf(ArrayIndexOutOfBoundsException.class);
        assertThatThrownBy(() -> Arrays.copyOfRange(values, 2, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Arrays.stream(values, 2, 1)).isInstanceOf(ArrayIndexOutOfBoundsException.class);
        assertThatThrownBy(() -> Arrays.copyOf(values, -1)).isInstanceOf(NegativeArraySizeException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "System.arraycopy(a, -1, b, 0, 0);",
            "System.arraycopy(a, 0, b, -1, 0);",
            "System.arraycopy(a, 1, b, 0, 2);",
            "System.arraycopy(a, 0, b, 1, 2);",
            "System.arraycopy(a, 0, b, 0, -1);",
            "System.arraycopy(a, 1, b, 1, Integer.MAX_VALUE);",
            "System.arraycopy(a, a.length + 1, b, b.length, 0);",
            "int p = 1; System.arraycopy(a, p, b, 0, p + 1);",
            "Arrays.fill(a, -1, 1, 0);",
            "Arrays.fill(a, 1, 3, 0);",
            "Arrays.fill(a, 2, 1, 0);",
            "Arrays.copyOf(a, -1);",
            "Arrays.copyOfRange(a, 3, 4);",
            "Arrays.copyOfRange(a, 2, 1);",
            "Arrays.stream(a, 1, 3);",
            "Arrays.sort(a, 2, 1);",
            "Arrays.parallelSort(a, 1, 3);",
            "Arrays.spliterator(a, 2, 3);",
            "Arrays.mismatch(a, 0, 1, b, 0, 3);",
            "Arrays.compareUnsigned(a, 0, 3, b, 0, 2);",
            "Arrays.binarySearch(b, 1, 3, 0);",
            "int x = Arrays.copyOfRange(a, 1, 4)[3];",
            "int x = a.clone()[2];",
            "try { Arrays.copyOfRange(a, 2, 1); } catch (IndexOutOfBoundsException ex) { return; }"
    })
    public void rejectsProvablyInvalidRanges(String operation) {
        assertThat(lines(new IndexOutOfBoundsRule(), SETUP + operation)).containsExactly(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "System.arraycopy(a, 0, b, 0, 2);",
            "System.arraycopy(a, a.length, b, b.length, 0);",
            "Arrays.fill(a, 2, 2, 0);",
            "Arrays.copyOf(a, 3);",
            "Arrays.copyOfRange(a, 2, 4);",
            "Arrays.stream(a, 2, 2);",
            "Arrays.parallelSort(a, 1, 2);",
            "Arrays.spliterator(a, 2, 2);",
            "Arrays.equals(a, 0, 2, b, 0, 2);",
            "int x = Arrays.copyOfRange(a, 1, 4)[2];",
            "int x = a.clone()[1];",
            "try { System.arraycopy(a, 0, b, 1, 2); } catch (IndexOutOfBoundsException ex) { return; }",
            "try { Arrays.fill(a, 2, 1, 0); } catch (IllegalArgumentException ex) { return; }",
            "class Arrays { public static void sort(int[] v, int lo, int hi) {} } Arrays.sort(a, 0, 9);",
            "class System { public static void arraycopy(int[] v, int i, int[] w, int j, int n) {} } " +
                    "System.arraycopy(a, 0, b, 0, 3);"
    })
    public void acceptsEmptyAndPaddedRangesAndRespectsTheActualMethod(String operation) {
        assertThat(lines(new IndexOutOfBoundsRule(), SETUP + operation)).isEmpty();
    }
}

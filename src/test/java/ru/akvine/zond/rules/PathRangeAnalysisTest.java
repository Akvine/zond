package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.*;

import org.junit.jupiter.api.Test;

import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.flow.FlowAnalysis.Kind;

import java.util.List;
import java.util.Map;
import java.util.Set;

class PathRangeAnalysisTest {
    private List<Integer> lines(Kind kind, String code) {
        List<SourceFile> sources = RuleTests.project(Map.of("Sample.java", "class Sample {\n" + code + "}"));
        return FlowAnalysis.of(sources).findings(Set.of(kind)).stream()
                .map(f -> f.finding().node().getBegin().orElseThrow().line - 1).sorted().toList();
    }

    @Test
    public void zeroRemovedInsideAnInterval() {
        assertThat(lines(CONSTANT_CONDITION, """
                boolean check(int x) {
                    if (x == 0) return false;
                    return x != 0;
                }
                """)).containsExactly(3);
    }

    @Test
    public void disjunctionPreservesTheGap() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int run(int x) {
                    if (x < -3 || x > 3) {
                        if (x == 0) return 7 / x;
                    }
                    return 0;
                }
                """)).isEmpty();
    }

    @Test
    public void selectByFlagAfterJoin() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int run(boolean special) {
                    int d;
                    if (special) d = 0; else d = 2;
                    if (!special) return 1 / d;
                    return 10 / d;
                }
                """)).containsExactly(5);
    }

    @Test
    public void flagPreservesCompoundRangeGuard() {
        assertThat(lines(INDEX_OUT_OF_BOUNDS, """
                int run(int i) {
                    int[] a = new int[4];
                    boolean valid = i >= 0 && i < a.length;
                    if (valid) return a[i];
                    if (i >= 0) return a[i];
                    return 0;
                }
                """)).containsExactly(5);
    }

    @Test
    public void ternaryAndAssignmentRespectFlagPolarity() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int run(boolean positive) {
                    int a = positive ? 3 : 0;
                    int b;
                    b = !positive ? 2 : 0;
                    if (positive) return a / b;
                    return b / a;
                }
                """)).containsExactly(5, 6);
    }

    @Test
    public void numericDiscriminatorRecoversNullness() {
        assertThat(lines(NULL_DEREFERENCE, """
                void run(boolean bad) {
                    String value;
                    int code;
                    if (bad) { code = 404; value = null; }
                    else { code = 200; value = "OK"; }
                    if (code == 200) value.trim();
                    else value.length();
                }
                """)).containsExactly(7);
    }

    @Test
    public void changedDiscriminatorOrValueInvalidatesImplication() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int run(boolean a, boolean b, int n) {
                    int d = a ? 0 : 1;
                    a = b;
                    if (a) return 1 / d;
                    int k = b ? 0 : 1;
                    k = n;
                    if (b) return 2 / k;
                    return 1;
                }
                """)).isEmpty();
    }

    @Test
    public void transitiveComparisonAndEquality() {
        assertThat(lines(CONSTANT_CONDITION, """
                boolean run(int x, int y, int z) {
                    if (x >= y || y > z) return false;
                    return z <= x;
                }
                """)).containsExactly(3);
        assertThat(lines(DIVISION_BY_ZERO, """
                int run(int x, int y) {
                    if (x != y) return 0;
                    return 1 / (y - x);
                }
                """)).containsExactly(3);
    }

    @Test
    public void noRelationAfterWriteOrUnrelatedBranch() {
        assertThat(lines(CONSTANT_CONDITION, """
                boolean run(int x, int y, int z, boolean flag) {
                    if (flag && x < y) log();
                    if (x < y) { y = z; return y > x; }
                    return flag;
                }
                """)).isEmpty();
    }

    @Test
    public void switchWithAlternativesAndFallThrough() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int run(int n) {
                    switch (n) {
                        case 0: return 1 / n;
                        case 2:
                        case 3: return 2 / (n - 2);
                        default: if (n == 0) return 3 / n;
                    }
                    return 0;
                }
                """)).containsExactly(3);
    }

    @Test
    public void switchExpressionSkipsImpossibleArmsAndReturnsRange() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int run(int x) {
                    if (x < 1 || x > 2) return 0;
                    int d = switch (x) { case 1, 2 -> 0; default -> 1 / 0; };
                    return 4 / d;
                }
                """)).containsExactly(4);
    }

    @Test
    public void longIsNotConfinedToInt() {
        assertThat(lines(CONSTANT_CONDITION, """
                boolean wide(long n) { return n > 2147483647; }
                boolean small(byte n) { return n > 127; }
                boolean letter(char c) { return c < 0; }
                boolean shorter(short n) { return n < -32768; }
                """)).containsExactly(2, 3, 4);
    }

    @Test
    public void exactIntegerOverflowAndNarrowingFollowJava() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int a() { int x = 2147483647; return 3 / (x + 1 - Integer.MIN_VALUE); }
                long b() { long x = 9223372036854775807L; return 3 / (x + 1 - Long.MIN_VALUE); }
                int c() { return 1 / (byte) 256; }
                int d() { byte x = 127; x++; return 1 / (x + 128); }
                int e() { return 3 / (int) 4294967296L; }
                """)).containsExactly(1, 2, 3, 4, 5);
    }

    @Test
    public void incrementMayWrapAndWideningMustNotInventAnInvariant() {
        assertThat(lines(CONSTANT_CONDITION, """
                boolean run(int x) {
                    if (x < 0) return false;
                    x++;
                    return x >= 0;
                }
                """)).isEmpty();
    }

    @Test
    public void divideAndRemainderUseBothOperandRanges() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int quotient(int d) { if (d < 8 || d > 12) return 1; return 4 / (7 / d); }
                int remainder() { return 42 / (-12 % 4); }
                int product(int x) { return 42 / (x * 0); }
                """)).containsExactly(1, 2, 3);
    }

    @Test
    public void mathBoundsAndMasks() {
        assertThat(lines(CONSTANT_CONDITION, """
                boolean clamp(int n) { return Math.min(20, Math.max(0, n)) > 20; }
                boolean modulo(int n) { return Math.floorMod(n, 5) < 0; }
                boolean mask(int n) { return (n & 255) > 255; }
                boolean notSafe(int n) { return Math.abs(n) < 0; }
                """)).containsExactly(1, 2, 3);
    }

    @Test
    public void indexEqualToOrBeyondDynamicLength() {
        assertThat(lines(INDEX_OUT_OF_BOUNDS, """
                int run(int[] data, int i) {
                    if (i >= data.length) return data[i];
                    if (i >= 0) return data[i];
                    return data[data.length];
                }
                """)).containsExactly(2, 4);
    }

    @Test
    public void indexInvariantInvalidatedAfterArrayReplacement() {
        assertThat(lines(INDEX_OUT_OF_BOUNDS, """
                int run(int[] data, int[] other, int i) {
                    if (i < data.length) return 0;
                    data = other;
                    return data[i];
                }
                """)).isEmpty();
    }

    @Test
    public void longLimitsDoNotOverflowDuringRefinement() {
        assertThat(lines(CONSTANT_CONDITION, """
                boolean smaller(long x) { return x < Long.MIN_VALUE; }
                boolean bigger(long x) { return Long.MAX_VALUE < x; }
                boolean mixed(long x) { return x == 4294967296L; }
                """)).containsExactly(1, 2);
    }

    @Test
    public void noAssumptionsForFloatingPointOrUnknownCalls() {
        assertThat(lines(DIVISION_BY_ZERO, """
                double run(double x) { return x / 0; }
                double other() { return 1 / (double) 0; }
                int unknown(int x) { if (x == 0) return 2; x = read(); return 1 / x; }
                """)).isEmpty();
    }

    @Test
    public void dynamicLengthThroughSavedComparisonAndCopy() {
        assertThat(lines(INDEX_OUT_OF_BOUNDS, """
                int run(int[] data, int i) {
                    int limit = data.length;
                    boolean outside = i >= limit;
                    if (outside) return data[i];
                    if (i >= 0) return data[i];
                    return 0;
                }
                """)).containsExactly(4);
    }

    @Test
    public void savedComparisonInvalidatedOnEitherWrite() {
        assertThat(lines(INDEX_OUT_OF_BOUNDS, """
                int run(int[] data, int[] other, int i, int j) {
                    boolean outside = i >= data.length;
                    i = j;
                    if (outside) return data[i];
                    boolean beyond = j >= data.length;
                    data = other;
                    if (beyond) return data[j];
                    return 0;
                }
                """)).isEmpty();
    }

    @Test
    public void orderedVariablesPropagateNewBounds() {
        assertThat(lines(CONSTANT_CONDITION, """
                boolean run(int a, int b, int c) {
                    if (a >= b || b >= c) return false;
                    if (c > 0) return false;
                    return a >= -1;
                }
                """)).containsExactly(4);
    }

    @Test
    public void switchBlocksAndDefaultInTheMiddle() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int run(int x) {
                    int d = switch (x) {
                        case -1 -> { int y = x + 1; yield y; }
                        default -> { if (x == 0) yield 2 / x; yield 0; }
                        case 0 -> { yield x; }
                    };
                    return 1 / d;
                }
                """)).containsExactly(7);
    }

    @Test
    public void sideEffectsDoNotCreateRelationsWithOldOperands() {
        assertThat(lines(CONSTANT_CONDITION, """
                boolean run(int i, int j) {
                    if (i == j++) return i == j;
                    return i < i++;
                }
                """)).isEmpty();
    }

    @Test
    public void typedAssignmentsAndMethodResultsPreserveWidth() {
        assertThat(lines(DIVISION_BY_ZERO, """
                long wide() { return 2147483647; }
                long call() { return 2 / (wide() + 1 - 2147483648L); }
                long local() { long n = 2147483647; return 2 / (n + 1 - 2147483648L); }
                int step() { short n = 32767; n += 1; return 2 / (n + 32768); }
                double floating() { double d = 2; return d / 0; }
                """)).containsExactly(2, 3, 4);
    }

    @Test
    public void loopsDoNotKeepFirstIterationOnly() {
        assertThat(lines(INDEX_OUT_OF_BOUNDS, """
                int run(int[] a, int n) {
                    int sum = 0;
                    for (int i = 0; i < a.length; i++) sum += a[i];
                    int j = 0;
                    while (j < a.length) j++;
                    return sum + a[j];
                }
                """)).containsExactly(6);
    }

    @Test
    public void repeatedOrderingRestoresValuesInBothDirections() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int run(int x, int y) {
                    int d;
                    if (x < y) d = 0; else d = 2;
                    if (y <= x) return 1 / d;
                    return 2 / d;
                }
                """)).containsExactly(5);
        assertThat(lines(DIVISION_BY_ZERO, """
                int run(int x, int y, int z) {
                    int d = x < y ? 0 : 1;
                    y = z;
                    if (x < y) return 1 / d;
                    return d;
                }
                """)).isEmpty();
    }

    @Test
    public void multipleCaseJoinsKeepEarlierAlternatives() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int run(int code) {
                    int d;
                    switch (code) {
                        case 0 -> d = 0;
                        case 1 -> d = 1;
                        default -> d = 2;
                    }
                    if (code == 0) return 1 / d;
                    return d;
                }
                """)).containsExactly(8);
    }

    @Test
    public void inferredLocalTypesAndLoopWidening() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int fromByte() { var x = (byte) 127; ++x; return 1 / (x + 128); }
                long fromLong() { var x = 2147483647L; x++; return 1 / (x - 2147483648L); }
                """)).containsExactly(1, 2);
        assertThat(lines(CONSTANT_CONDITION, """
                boolean loop(int n) {
                    byte x = 0;
                    while (n-- > 0) x++;
                    return x > 127;
                }
                """)).containsExactly(4);
    }

    @Test
    public void upperBoundOnLengthProvesInvalidConstantIndex() {
        assertThat(lines(INDEX_OUT_OF_BOUNDS, """
                int a(int[] data) {
                    if (data.length < 2) return data[1];
                    return data[1];
                }
                int b(int[] data, int[] other) {
                    if (data.length < 2) { data = other; return data[1]; }
                    return 0;
                }
                """)).containsExactly(2);
    }
}

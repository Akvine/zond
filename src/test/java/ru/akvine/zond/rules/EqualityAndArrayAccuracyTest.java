package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.ArrayMethodsRule;
import ru.akvine.zond.rules.logical.IncompatibleTypesRule;
import ru.akvine.zond.rules.logical.ReferenceEqualityRule;

import static org.assertj.core.api.Assertions.assertThat;

public class EqualityAndArrayAccuracyTest {
    @ParameterizedTest
    @ValueSource(strings = {"AtomicBoolean", "AtomicInteger", "AtomicIntegerArray", "AtomicLong", "AtomicLongArray",
            "AtomicReference<Integer>", "AtomicReferenceArray<String>", "DoubleAccumulator", "DoubleAdder",
            "LongAccumulator", "LongAdder"})
    public void detectsIdentityInsteadOfValueComparisonInEachForm(String type) {
        String code = """
                import java.util.Objects;
                import java.util.concurrent.atomic.*;
                import java.util.function.Predicate;
                class Counters {
                    boolean same(%1$s before, %1$s after) {
                        boolean direct = before.equals(after);
                        boolean wrapped = Objects.equals(after, before);
                        boolean predicate = Predicate.isEqual(before).test(after);
                        boolean qualified = java.util.function.Predicate.isEqual(after).test(before);
                        boolean identity = before == after;
                        boolean missing = Objects.equals(before, null);
                        return direct && wrapped && predicate;
                    }
                }
                """.formatted(type);
        assertThat(RuleTests.lines(new IncompatibleTypesRule(), code)).containsExactlyInAnyOrder(6, 7, 8, 9);
    }

    @Test
    public void excludesValueReadsAndProjectClassesWithTheirOwnEquality() {
        String code = """
                import java.util.Objects;
                import java.util.concurrent.atomic.AtomicLongArray;
                import java.util.concurrent.atomic.AtomicReference;
                class AtomicInteger {
                    public boolean equals(Object other) { return other instanceof AtomicInteger; }
                }
                class Counters {
                    boolean same(AtomicInteger a, AtomicInteger b, AtomicReference<String> x,
                                 AtomicReference<String> y, AtomicLongArray p, AtomicLongArray q) {
                        return a.equals(b) && Objects.equals(a, b)
                                && java.util.function.Predicate.isEqual(a).test(b)
                                && Objects.equals(x.get(), y.get()) && p.get(0) == q.get(0);
                    }
                }
                """;
        assertThat(RuleTests.lines(new IncompatibleTypesRule(), code)).isEmpty();
    }

    @Test
    public void comparesBuilderContentsOnlyThroughTextApis() {
        String code = """
                import java.util.Objects;
                class Text {
                    boolean matches(StringBuilder left, StringBuilder right, String text) {
                        boolean a = left.equals(right);
                        boolean b = "key".equals(left);
                        boolean c = Objects.equals(left, right);
                        boolean d = java.util.function.Predicate.isEqual(left).test(right);
                        boolean e = text.equals(left);
                        return text.contentEquals(left) && left.toString().equals(right.toString());
                    }
                }
                """;
        assertThat(RuleTests.lines(new IncompatibleTypesRule(), code)).containsExactlyInAnyOrder(4, 5, 6, 7, 8);
    }

    @Test
    public void preservesIdentityShortcutsWithAFallbackToValueEquality() {
        String code = """
                import com.google.common.base.Optional;
                class Tags {
                    boolean equal(Optional<String> one, Optional<String> two) {
                        return one == two || (one.equals(two));
                    }
                }
                """;
        assertThat(RuleTests.lines(new ReferenceEqualityRule(), code)).isEmpty();
    }

    @Test
    public void distinguishesArrayContentsFromIdentityOrNullChecks() {
        String code = """
                class Matrix {
                    boolean equal(String[] a, String[] b) { return a == b; }
                    boolean different(byte[] a, byte[] b) { return a != b; }
                    boolean sameIdentity(String[] a, String[] b) { return a == b; }
                    boolean check(int[] a, int[] b) { return a == b || java.util.Arrays.equals(a, b); }
                    boolean empty(int[] a) { return a == null; }
                    boolean fast(int[] a, int[] b) { if (a == b) { return true; } return false; }
                }
                """;
        assertThat(RuleTests.lines(new ArrayMethodsRule(), code)).containsExactly(2, 3);
    }

    @Test
    public void distinguishesSpreadArraysFromNestedArraysInVarargs() {
        String code = """
                import java.util.Arrays;
                import java.util.Objects;
                class Matrix {
                    int hash(String key, String[] row, String[][] a, String[][] b, int[] indices) {
                        int wrong = Objects.hash(key, row, a);
                        boolean shallow = Arrays.equals(a, b);
                        int outer = java.util.Arrays.hashCode(b);
                        int nested = Objects.hash(a);
                        int primitive = Objects.hash(indices);
                        int spread = Objects.hash(row);
                        boolean deep = Arrays.deepEquals(a, b);
                        return Objects.hash(key, Arrays.hashCode(row), Arrays.deepHashCode(a));
                    }
                }
                """;
        assertThat(RuleTests.lines(new ArrayMethodsRule(), code)).containsExactlyInAnyOrder(5, 6, 7, 8, 9);
    }

    @Test
    public void findsArraysInBothConditionalBranchesAndSkipsTextOverloads() {
        String code = """
                class Render {
                    void show(boolean flag, int[] ids, char[] text) {
                        System.out.println(flag ? "empty" : ids);
                        System.out.println(flag ? ids : "empty");
                        System.err.print(flag ? ids : null);
                        System.out.println(flag ? java.util.Arrays.toString(ids) : "empty");
                        System.out.println(text);
                        System.out.println(flag ? text : null);
                    }
                }
                """;
        assertThat(RuleTests.lines(new ArrayMethodsRule(), code)).containsExactly(3, 4, 5);
    }
}

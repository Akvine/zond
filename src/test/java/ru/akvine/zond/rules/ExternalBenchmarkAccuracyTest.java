package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ArrayMethodsRule;
import ru.akvine.zond.rules.logical.BigDecimalMisuseRule;
import ru.akvine.zond.rules.logical.EqualsHashCodeRule;
import ru.akvine.zond.rules.logical.EqualsWrongSignatureRule;
import ru.akvine.zond.rules.logical.FloatingPointEqualityRule;
import ru.akvine.zond.rules.logical.IdenticalOperandsRule;
import ru.akvine.zond.rules.logical.IgnoredResultRule;
import ru.akvine.zond.rules.logical.IncompatibleTypesRule;
import ru.akvine.zond.rules.logical.InvalidShiftDistanceRule;
import ru.akvine.zond.rules.logical.PureCallResultIgnoredRule;
import ru.akvine.zond.rules.logical.ReferenceEqualityRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ExternalBenchmarkAccuracyTest {
    @Test
    public void waitingOnAnAsyncOperationIsObservableEvenWhenReturnValueIsIgnored() {
        String code = """
                import java.util.*;
                import java.util.concurrent.*;
                class Cache {
                    ExecutorAdapter adapter;
                    Object waitFor(Future<?> task) { return adapter.get(task); }
                    Object await(CompletableFuture<?> task) { return task.join(); }
                    Object load(CompletableFuture<?> task) throws Exception { return task.get(); }
                    Object lookup(Map<String, String> map) { return map.get("key"); }
                    void run(CompletableFuture<?> task, Map<String, String> map) throws Exception {
                        waitFor(task);
                        await(task);
                        load(task);
                        lookup(map);
                    }
                }
                """;
        assertThat(RuleTests.checkProject(new PureCallResultIgnoredRule(), Map.of("Cache.java", code)))
                .extracting(Violation::line).containsExactly(13);
    }

    @Test
    public void twoNormalizedDecimalsHaveCanonicalScale() {
        String code = """
                import java.math.BigDecimal;
                class Price {
                    void check(BigDecimal a, BigDecimal b) {
                        a.stripTrailingZeros().equals(b.stripTrailingZeros());
                        a.equals(b.stripTrailingZeros());
                        a.stripTrailingZeros().equals(b);
                        a.equals(b);
                    }
                }
                """;
        assertThat(RuleTests.lines(new BigDecimalMisuseRule(), code)).containsExactly(5, 6, 7);
    }

    @Test
    public void optionalAndTimeValuesAreNotIdentityTokens() {
        String code = """
                import java.util.Optional;
                import java.time.LocalDate;
                class Value {
                    void compare(Optional<String> a, Optional<String> b, LocalDate first, LocalDate second) {
                        boolean different = a != b;
                        boolean same = first == second;
                        boolean empty = a == null;
                        boolean fast = a == b || a.equals(b);
                        LocalDate normalized = normalize(first);
                        boolean unchanged = first == normalized;
                    }
                }
                """;
        assertThat(RuleTests.lines(new ReferenceEqualityRule(), code)).containsExactly(5, 6);
        assertThat(RuleTests.lines(new ReferenceEqualityRule(), """
                import app.Optional;
                class Service { boolean test(Optional x, Optional y) { return x == y; } }
                """)).isEmpty();
    }

    @Test
    public void bothFormsOfObjectEqualityRespectShadowingAndSideEffects() {
        String code = """
                import java.util.Objects;
                class Value {
                    String key;
                    volatile String current;
                    boolean test(String other) {
                        boolean equal = key.equals(this.key);
                        boolean same = Objects.equals(other, (other));
                        int order = other.compareTo(other);
                        boolean separateReads = current.equals(current);
                        boolean dynamic = poll().equals(poll());
                        boolean movement = Objects.equals(i++, i++);
                        return key.equals(other);
                    }
                    boolean other(String key) { return this.key.equals(key); }
                }
                """;
        assertThat(RuleTests.lines(new IdenticalOperandsRule(), code)).containsExactly(6, 7, 8);
        assertThat(RuleTests.lines(new IdenticalOperandsRule(), """
                import com.google.common.base.Objects;
                class Value { boolean test(String a) { return Objects.equal(a, a); } }
                """)).containsExactly(2);
    }

    @Test
    public void assignmentAndBulkUpdatesRequireTheSameStableTarget() {
        String code = """
                import java.util.List;
                class Store {
                    List<String> tags;
                    volatile int signal;
                    void run(int unused) {
                        this.tags = tags;
                        tags.removeAll(this.tags);
                        signal = signal;
                        other().retainAll(other());
                    }
                    void copy(List<String> tags) {
                        this.tags = tags;
                        this.tags.addAll(tags);
                        tags = tags;
                    }
                }
                """;
        assertThat(RuleTests.lines(new IdenticalOperandsRule(), code)).containsExactlyInAnyOrder(6, 7, 14);
    }

    @Test
    public void nanChecksAreNotIdenticalOperandErrors() {
        String code = """
                import static java.lang.Double.NaN;
                class Data {
                    void check(double x, float y, int count) {
                        boolean missing = x != x;
                        boolean present = y == y;
                        boolean suspicious = count == count;
                        boolean alwaysFalse = 0 == Double.NaN;
                        boolean alwaysTrue = Float.NaN != Float.NaN;
                        boolean direct = x == NaN;
                        boolean fine = Double.isNaN(x);
                    }
                }
                """;
        assertThat(RuleTests.lines(new IdenticalOperandsRule(), code)).containsExactly(6);
        assertThat(RuleTests.lines(new FloatingPointEqualityRule(), code)).containsExactly(7, 8, 9);
    }

    @Test
    public void incompatibleEqualityAndNullContractAreDistinctFromNullSafeComparison() {
        String code = """
                import java.util.Objects;
                class Compare {
                    void check(Integer id, Long key) {
                        Objects.equals(id, key);
                        Objects.equals(id, 1);
                        id.equals(null);
                        Objects.equals(id, null);
                        assertFalse(id.equals(null));
                    }
                }
                """;
        assertThat(RuleTests.lines(new IncompatibleTypesRule(), code)).containsExactly(4, 6);
        String custom = """
                class Objects { static boolean equals(Object a, Object b) { return false; } }
                class Compare {
                    boolean compare(String s) { return Objects.equals(s, s) || Objects.equals(s, 1); }
                    @Test void contract() { value.equals(null); }
                }
                """;
        assertThat(RuleTests.lines(new IncompatibleTypesRule(), custom)).isEmpty();
        assertThat(RuleTests.lines(new IdenticalOperandsRule(), custom)).isEmpty();
    }

    @Test
    public void arrayRenderingDependsOnTheActualOverload() {
        String code = """
                import java.util.*;
                class Samples {
                    void show(int[] a, int[] b, char[] c, int[][] matrix) {
                        System.out.println(c);
                        String text = String.valueOf(c);
                        System.err.print(a);
                        String bad = String.valueOf(matrix);
                        String other = "value=" + a;
                        text += c;
                        Objects.equals(a, b);
                        Objects.hashCode(a);
                        String ok = Arrays.deepToString(matrix);
                        boolean equal = Arrays.equals(a, b);
                        System.out.println(new byte[8]);
                    }
                }
                """;
        assertThat(RuleTests.lines(new ArrayMethodsRule(), code))
                .containsExactlyInAnyOrder(6, 7, 8, 9, 10, 11, 14);
    }

    @Test
    public void onlyDiscardedQueriesAreReported() {
        String code = """
                import java.util.*;
                class Query {
                    boolean run(Optional<Integer> value, List<Integer> ids) {
                        value.isPresent();
                        Optional.empty();
                        Map.of(1, 2);
                        Objects.hashCode(ids);
                        ids.toArray();
                        value.orElseThrow();
                        value.ifPresent(System.out::println);
                        value.map(this::save);
                        try { List.copyOf(ids); } catch (NullPointerException expected) { return false; }
                        return value.isEmpty();
                    }
                }
                """;
        assertThat(RuleTests.lines(new IgnoredResultRule(), code)).containsExactly(4, 5, 6, 7, 8);
    }

    @Test
    public void onlyRealEqualityOverridesNeedMatchingHashCodes() {
        String code = """
                class ParentEquality {
                    public boolean equals(Object input) { return super.equals(input); }
                }
                class Changed {
                    public boolean equals(Object input) { return super.equals(this); }
                }
                class Overload {
                    public boolean equals(Overload input) { return false; }
                }
                class Score {
                    public int equals(Score input) { return 0; }
                }
                enum Flag {
                    A, B;
                    public boolean equals(Flag f) { return this == f; }
                }
                """;
        assertThat(RuleTests.lines(new EqualsHashCodeRule(), code)).containsExactly(5);
        assertThat(RuleTests.lines(new EqualsWrongSignatureRule(), code)).containsExactly(8, 15);
    }

    @Test
    public void boxedAndStaticEqualityMethodsDoNotOverrideObjectEquals() {
        String code = """
                class Boxed {
                    public Boolean equals(Boxed other) { return false; }
                }
                class Static {
                    public static boolean equals(Static other) { return false; }
                    public static boolean equals(Static first, Static second) { return first == second; }
                }
                class Overloaded {
                    public boolean equals(Overloaded other) { return false; }
                    public boolean equals(Object other) { return super.equals(other); }
                }
                """;
        assertThat(RuleTests.lines(new EqualsWrongSignatureRule(), code)).containsExactly(2, 5);
        assertThat(RuleTests.lines(new EqualsHashCodeRule(), code)).isEmpty();
    }

    @Test
    public void equalityCanDeliberatelyIncludeScaleOrVerifyTheNullContract() {
        String code = """
                import java.math.BigDecimal;
                import org.junit.Assert;
                class Price {
                    BigDecimal price;
                    public boolean equals(Object other) {
                        return other instanceof Price p && price.equals(p.price);
                    }
                    public int hashCode() { return price.hashCode(); }
                    boolean equals(Price p) { return price.equals(p.price); }
                }
                class ContractAssertions extends Assert {
                    void check(Object value) { value.equals(null); }
                }
                class Service {
                    boolean check(Object value) { return value.equals(null); }
                }
                """;
        assertThat(RuleTests.lines(new BigDecimalMisuseRule(), code)).containsExactly(9);
        assertThat(RuleTests.lines(new IncompatibleTypesRule(), code)).containsExactly(15);
    }

    @Test
    public void shiftWidthDependsOnlyOnPromotedLeftOperand() {
        String code = """
                class Bits {
                    long pack(int n, long wide, byte small, int count) {
                        long a = n << 32L;
                        long b = (long) n << 32;
                        long c = wide >>> 63;
                        long d = wide >> 0x40;
                        int e = small << 32;
                        int f = n >>> (-1);
                        int g = n >> count;
                        int h = n << 31;
                        return 1L << 48;
                    }
                }
                """;
        assertThat(RuleTests.lines(new InvalidShiftDistanceRule(), code)).containsExactly(3, 6, 7, 8);
    }
}

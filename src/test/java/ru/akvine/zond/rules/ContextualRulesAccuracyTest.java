package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.AbsOfHashCodeRule;
import ru.akvine.zond.rules.logical.BigDecimalMisuseRule;
import ru.akvine.zond.rules.logical.CompareToEqualsOneRule;
import ru.akvine.zond.rules.logical.IdenticalOperandsRule;
import ru.akvine.zond.rules.logical.IncompatibleTypesRule;
import ru.akvine.zond.rules.logical.InvalidShiftDistanceRule;
import ru.akvine.zond.rules.logical.PureCallResultIgnoredRule;
import ru.akvine.zond.rules.logical.ReferenceEqualityRule;
import ru.akvine.zond.rules.support.LocalConstruction;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ContextualRulesAccuracyTest {
    @Test
    public void shiftWidthDependsOnLeftOperandAndReachability() {
        String code = """
                class Packet {
                    static final int WIDTH = 16 + 16;
                    int mutable = 32;
                    long read(int flags, long wide, byte low) {
                        int n = 32;
                        flags <<= WIDTH;
                        wide >>>= +64;
                        low >>= -1;
                        wide <<= WIDTH;
                        int dead = n == 32 ? 0 : flags << n;
                        int live = n > 32 ? 0 : flags << n;
                        if (n != 32) { flags <<= n; }
                        flags <<= mutable;
                        int changed = 32;
                        (changed) = 2;
                        flags >>= changed;
                        return flags << +32L;
                    }
                }
                """;
        assertThat(RuleTests.lines(new InvalidShiftDistanceRule(), code))
                .containsExactlyInAnyOrder(6, 7, 8, 11, 17);
    }

    @Test
    public void onlyComparableContractAndUnmodifiedResultsAreChecked() {
        String code = """
                class Version implements Comparable<Version> {
                    static final int PRIOR = -1;
                    public int compareTo(Version v) { return 7; }
                    int compareTo(String s) { return 1; }
                    void run(Version other) {
                        boolean a = compareTo(other) == (-5);
                        boolean b = -PRIOR != this.compareTo(other);
                        int order = compareTo(other);
                        boolean c = 01L == order;
                        boolean d = order < 0;
                        boolean e = compareTo("literal") == 1;
                        int rewritten = compareTo(other);
                        (rewritten)++;
                        boolean f = rewritten == 1;
                        boolean g = compareTo(other) == (1 - 1);
                    }
                }
                """;
        assertThat(RuleTests.lines(new CompareToEqualsOneRule(), code)).containsExactly(6, 7, 9);
    }

    @Test
    public void decimalChecksHandlePrecisionContextAndEqualScales() {
        String code = """
                import java.math.*;
                import java.util.Objects;
                class Invoice {
                    void run(BigDecimal x, BigDecimal y, double value, MathContext mc) {
                        BigDecimal a = new BigDecimal(value, mc);
                        BigDecimal b = new BigDecimal(16777217.0f);
                        BigDecimal exact = new BigDecimal(0.5f, mc);
                        BigDecimal integral = new BigDecimal(2.0);
                        boolean p = Objects.equals(x, y);
                        boolean q = com.google.common.base.Objects.equal(x, y);
                        boolean r = Objects.equals((null), y);
                        boolean s = Objects.equals(x.setScale(2), y.setScale(1 + 1));
                        boolean t = x.setScale(2).equals(y.setScale(3));
                    }
                    BigDecimal balance;
                    public boolean equals(Object o) { return Objects.equals(balance, o); }
                }
                """;
        assertThat(RuleTests.lines(new BigDecimalMisuseRule(), code)).containsExactly(5, 6, 9, 10, 13);
    }

    @Test
    public void referencesRequireKnownValueClasses() {
        String code = """
                import java.math.BigInteger;
                class Account {
                    boolean same(BigInteger a, BigInteger b, Object x, Object y) {
                        if (a == null || x == y) { return false; }
                        return a != b;
                    }
                }
                """;
        assertThat(RuleTests.lines(new ReferenceEqualityRule(), code)).containsExactly(5);
        assertThat(RuleTests.lines(new ReferenceEqualityRule(), """
                class BigInteger { boolean same(BigInteger x, BigInteger y) { return x == y; } }
                """)).isEmpty();
    }

    @Test
    public void arrayAndLocalTypeChecksRespectPossibleSubtypes() {
        String code = """
                class Ticket {
                    enum A { OK }
                    enum B { OK }
                    interface Key {}
                    void compare(String s, int[] ids, Object any, Key key, Ticket t, A a, B b) {
                        ids.equals(s);
                        s.equals(ids);
                        ids.equals(any);
                        any.equals(t);
                        a.equals(b);
                        t.equals(s);
                        key.equals(s);
                        key.equals(t);
                        java.util.Objects.equals(ids, s);
                    }
                }
                """;
        assertThat(RuleTests.lines(new IncompatibleTypesRule(), code)).containsExactly(6, 7, 10, 11, 12, 14);
    }

    @Test
    public void erasedIteratorNeedsAnUnmodifiedTypedOrigin() {
        String code = """
                import java.util.*;
                class Session {
                    void run(Collection<String> names, Integer id, Iterator other) {
                        Iterator one = names.iterator();
                        id.equals(one.next());
                        Iterator two = names.iterator();
                        two = other;
                        id.equals(two.next());
                        id.equals(other.next());
                    }
                }
                """;
        assertThat(RuleTests.lines(new IncompatibleTypesRule(), code)).containsExactly(5);
    }

    @Test
    public void selfOperationsRespectVolatileReadsAndEffects() {
        String code = """
                import java.util.Set;
                class Report {
                    int count;
                    static int total;
                    volatile int signal;
                    void run(int[] data, String name, int i, Set<String> tags) {
                        data[i] = data[i];
                        data[i++] = data[i++];
                        signal = signal++;
                        count = count++;
                        count = --count;
                        int old = count;
                        count = old;
                        Report.total = total;
                        name.startsWith(name);
                        name.equalsIgnoreCase(name);
                        tags.contains(tags);
                        data[signal] = data[signal];
                        data[this.signal] = data[this.signal];
                        int saved = i;
                        i = saved;
                    }
                    void reset(int total) { Report.total = total; }
                }
                """;
        assertThat(RuleTests.lines(new IdenticalOperandsRule(), code))
                .containsExactlyInAnyOrder(7, 10, 11, 13, 14, 15, 16, 17);
    }

    @Test
    public void orderedFloatingPointChecksCanTestForNan() {
        assertThat(RuleTests.lines(new IdenticalOperandsRule(), """
                class Measurement {
                    void check(double x) {
                        boolean ordered = x <= x;
                        boolean known = x >= x;
                        boolean alwaysFalse = x < x;
                        boolean alsoFalse = x > x;
                    }
                }
                """)).containsExactly(5, 6);
    }

    @Test
    public void negativeRemainderRequiresUnsafeUseAsIndex() {
        String code = """
                import java.util.Random;
                class Shard {
                    void run(int[] shards, Object key, Random random) {
                        int bad = shards[key.hashCode() % shards.length];
                        int n = random.nextInt() % shards.length;
                        int bad2 = shards[n];
                        int safe = shards[random.nextInt(shards.length) % shards.length];
                        int alsoSafe = shards[Math.abs(key.hashCode()) % 256];
                        int risky = Math.abs(System.identityHashCode(key));
                        int fixed = shards[Math.floorMod(key.hashCode(), shards.length)];
                        int guarded = random.nextInt() % shards.length;
                        if (guarded >= 0) { int value = shards[guarded]; }
                        int other = Math.abs(key.hashCode() % shards.length);
                    }
                }
                """;
        assertThat(RuleTests.lines(new AbsOfHashCodeRule(), code)).containsExactlyInAnyOrder(4, 6, 9);
    }

    @Test
    public void explicitConversionForFormattingIsNotAnAccidentalConstructor() {
        String code = """
                import java.math.*;
                class Formatter {
                    void run(double x, float f) {
                        new BigDecimal(x, MathContext.DECIMAL64).stripTrailingZeros();
                        new BigDecimal(f, MathContext.DECIMAL32).stripTrailingZeros();
                        new BigDecimal(0.1, MathContext.DECIMAL64).stripTrailingZeros();
                        new BigDecimal(x, MathContext.UNLIMITED).stripTrailingZeros();
                        new BigDecimal(f, MathContext.DECIMAL64).stripTrailingZeros();
                    }
                }
                """;
        assertThat(RuleTests.lines(new BigDecimalMisuseRule(), code)).containsExactly(6, 7, 8);
    }

    @Test
    public void intermediateOverflowOccursBeforePromotion() {
        String code = """
                class Header {
                    long pack(long mask) {
                        long low = mask << (65536 * 65536 + 2);
                        return mask << (65536L * 65536 + 2);
                    }
                }
                """;
        assertThat(RuleTests.lines(new InvalidShiftDistanceRule(), code)).containsExactly(4);
    }

    @Test
    public void onlyTrivialConstructorsAndSettersAreAccepted() {
        SourceFile source = RuleTests.parse(Path.of("Counters.java"), """
                class Counters {
                    int value;
                    static int writes;
                    Counters(int n) { setValue(n); }
                    Counters(int n, int m) { setLogged(n); }
                    Counters() { writes = 1; }
                    void setValue(int n) { this.value = n; }
                    void setLogged(int n) { this.value = n; writes++; }
                    void run() { new Counters(2); new Counters(2, 0); new Counters(); }
                }
                """);
        ClassOrInterfaceDeclaration type = source.unit().getClassByName("Counters").orElseThrow();
        assertThat(source.nodesOf(ObjectCreationExpr.class))
                .extracting(creation -> LocalConstruction.onlyInitializes(creation, type))
                .containsExactly(true, false, false);
    }

    @Test
    public void copyingIntoCallerArrayIsAnObservableEffect() {
        String code = """
                class Buffers {
                    int[] copy(int[] input) {
                        int[] output = new int[input.length];
                        System.arraycopy(input, 0, output, 0, input.length);
                        return output;
                    }
                    int[] fill(int[] input, int[] output) {
                        System.arraycopy(input, 0, output, 0, input.length);
                        return output;
                    }
                    int[] alias(int[] input) {
                        int[] output = new int[input.length];
                        output = input;
                        System.arraycopy(input, 0, output, 0, input.length);
                        return output;
                    }
                    void run(int[] input, int[] dest) {
                        copy(input);
                        fill(input, dest);
                        alias(input);
                    }
                }
                """;
        assertThat(RuleTests.checkProject(new PureCallResultIgnoredRule(), Map.of("Buffers.java", code)))
                .extracting(Violation::line).containsExactly(18);
    }
}

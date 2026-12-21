package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.NarrowingCastRule;

import static org.assertj.core.api.Assertions.assertThat;

public class NarrowingRangePrecisionTest {
    private final NarrowingCastRule rule = new NarrowingCastRule();

    @Test
    public void calculatesActualTimeUnitAndTargetWidth() {
        assertThat(RuleTests.lines(rule, """
                import static java.util.concurrent.TimeUnit.MINUTES;
                import java.util.concurrent.TimeUnit;
                class Factory {
                    static final int TIME = 10;
                    int safe() { return (int) MINUTES.toMillis(TIME); }
                    short narrow() { return (short) MINUTES.toMillis(TIME); }
                    int unsafe() { return (int) TimeUnit.DAYS.toMillis(30); }
                    int unknown(long days) { return (int) MINUTES.toMillis(days); }
                }
                """)).containsExactly(6, 7, 8);
    }

    @Test
    public void distinguishesBoundedIndexAndExternalCounterInCallback() {
        assertThat(RuleTests.lines(rule, """
                import java.security.SecureRandom;
                class Dictionary {
                    private final SecureRandom rng = new SecureRandom();
                    Runnable work(int size, long counter) {
                        long choice = rng.nextInt(size);
                        return () -> {
                            int first = (int) (choice - 1);
                            int second = (int) choice;
                            int third = (int) counter;
                            int fourth = (int) (choice + 3);
                        };
                    }
                }
                """)).containsExactly(9, 10);
    }

    @Test
    public void temporaryLongRetainsOnlyTheValuesOfReachingWrites() {
        assertThat(RuleTests.lines(rule, """
                class Repository {
                    private int read() { return this.hashCode(); }
                    private long next() { return System.nanoTime(); }
                    int choose(boolean flag) {
                        long position = read();
                        int first = (int) position;
                        position = read();
                        int second = (int) position;
                        if (flag) {
                            position = next();
                        }
                        return (int) position;
                    }
                }
                """)).containsExactly(12);
    }

    @Test
    public void sumsAllWritesIncludingSwitchBranchesAndPriorValue() {
        String source = """
                class Total {
                    private int read(CharSequence s, int i) { return Character.getNumericValue(s.charAt(i)); }
                    int sum(CharSequence s) {
                        int total = 0;
                        for (int i = 0; i < 12; i++) {
                            switch (i) {
                                case 0:
                                case 1: total += read(s, i) * 2L; break;
                                default: total += read(s, i) * 10L;
                            }
                        }
                        return total;
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("12;", "100000;"))).containsExactly(8, 9);
        assertThat(RuleTests.lines(rule, source.replace("total = 0", "total = Integer.MAX_VALUE")))
                .containsExactly(8, 9);
        assertThat(RuleTests.lines(rule, source.replace("switch (i)", "i--; switch (i)")))
                .containsExactly(8, 9);
        assertThat(RuleTests.lines(rule, source.replace("s.charAt(i)", "i"))).containsExactly(8, 9);
    }

    @Test
    public void followsEveryCallAndAlternativeDefinitionOfPrivateParameter() {
        String source = """
                class Example {
                    private int limit(long n) {
                        int v = (int) (n % 11);
                        if (v == 10) { v = (int) (n % 10); }
                        return v;
                    }
                    private int update(int value) {
                        int total = 100;
                        for (int i = 0; i < 12; i++) {
                            total += value * 8L;
                        }
                        return total;
                    }
                    int first(long n) { int value = limit(n); return update(value); }
                    int second(int n) { return update(limit(n)); }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("update(limit(n))", "update(n)"))).containsExactly(10);
        assertThat(RuleTests.lines(rule, source.replace("v = (int) (n % 10)", "v = Integer.MAX_VALUE")))
                .containsExactly(10);
    }

    @Test
    public void remainderAndBitOperationsDoNotAutomaticallyProveThatValueFits() {
        assertThat(RuleTests.lines(rule, """
                class Example {
                    private long adjust(long value, long range) {
                        if (range == Long.MAX_VALUE) { return value; }
                        return value % range;
                    }
                    int read(long value) {
                        long small = adjust(value, 9) + 1;
                        int a = (int) small;
                        int b = (int) (value >>> 32);
                        int c = (int) (value >> 32);
                        byte d = (byte) (value & 255L);
                        int e = (int) (value & 255L);
                        int f = (int) (value % 5000000000L);
                        return (int) adjust(value, Long.MAX_VALUE);
                    }
                }
                """)).containsExactly(9, 11, 13, 14);
    }

    @Test
    public void unrelatedLibraryNamesAndReassignmentDoNotConferABound() {
        assertThat(RuleTests.lines(rule, """
                class Random { int nextInt(int count) { return Integer.MIN_VALUE; } }
                class Example {
                    int read(Random random, long other) {
                        long value = random.nextInt(10);
                        int first = (int) (value - 1);
                        value = other;
                        return (short) value;
                    }
                }
                """)).containsExactly(5, 7);
    }
}

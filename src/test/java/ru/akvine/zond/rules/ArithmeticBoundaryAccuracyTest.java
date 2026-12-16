package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.IndexWithoutLengthCheckRule;
import ru.akvine.zond.rules.logical.IntOverflowBeforeLongRule;
import ru.akvine.zond.rules.logical.SignedMaskRule;

import static org.assertj.core.api.Assertions.assertThat;

public class ArithmeticBoundaryAccuracyTest {
    @Test
    public void checksIntProductsBeforeWideningArgumentsAndCasts() {
        assertThat(RuleTests.lines(new IntOverflowBeforeLongRule(), """
                class Timer {
                    void delay(long millis) {}
                    void retry(long nanos) {}
                    void retry(int nanos) {}
                    void configure(int seconds) {
                        delay(seconds * 1000);
                        delay(1000L * seconds);
                        retry(seconds * 1000);
                        long a = (long) (seconds * 1000);
                        double b = ((double) seconds) * 1000;
                        delay(24 * 60 * 60 * 1000);
                    }
                }
                """)).containsExactly(6, 9);
    }

    @Test
    public void distinguishesWideningAfterAdditionFromWideArithmeticAndRespectsGuards() {
        assertThat(RuleTests.lines(new IntOverflowBeforeLongRule(), """
                class Estimate {
                    double next(int n) {
                        if (n > 500) {
                            double value = n + 1;
                            double wide = n + 1d;
                            return value / wide;
                        }
                        return 1 + n;
                    }
                    double previous(int n) {
                        if (n < 0) {
                            return n - 1;
                        }
                        return n - 1;
                    }
                    double safe(int n) {
                        if (n >= 10000) {
                            return 0;
                        }
                        return n + 1;
                    }
                }
                """)).containsExactly(4, 12);
    }

    @Test
    public void excludesProductsProvenToFitInt() {
        assertThat(RuleTests.lines(new IntOverflowBeforeLongRule(), """
                class Limits {
                    long compute(int n, short a, short b) {
                        long x = a * b;
                        long y = n * 1;
                        long z = (n & 255) * 2000;
                        if (n >= 0 && n < 4096) {
                            return n * 2000;
                        }
                        return 2000 * n;
                    }
                }
                """)).containsExactly(9);
    }

    @Test
    public void usesBothSignedLimitsWhenProvingSafeUnitConversions() {
        assertThat(RuleTests.lines(new IntOverflowBeforeLongRule(), """
                class Units {
                    long checked(int seconds) {
                        if (seconds < Integer.MIN_VALUE / 1000 || seconds > Integer.MAX_VALUE / 1000) {
                            throw new IllegalArgumentException();
                        }
                        return seconds * 1000;
                    }
                    long uncheckedNegative(int seconds) {
                        if (seconds > Integer.MAX_VALUE / 1000) {
                            throw new IllegalArgumentException();
                        }
                        return seconds * 1000;
                    }
                    long alwaysOverflows() {
                        return Integer.MAX_VALUE * 2;
                    }
                }
                """)).containsExactly(12, 15);
    }

    @Test
    public void followsAnIntProductOnceIntoWiderArithmeticAndRespectsReassignments() {
        assertThat(RuleTests.lines(new IntOverflowBeforeLongRule(), """
                class Stats {
                    double mean(int n, int m) {
                        final int product = n * m;
                        double half = product / 2.0;
                        double fraction = product / (double) n;
                        return half + fraction;
                    }
                    double overwritten(int n, int m) {
                        int product = n * m;
                        product = 42;
                        return product / 2.0;
                    }
                    double safe(int n) {
                        if (n >= 0 && n < 1000) {
                            int product = n * 100;
                            return product / 2.0;
                        }
                        return 0;
                    }
                    double widened(int n, int m) {
                        long product = (long) n * m;
                        return product / 2.0;
                    }
                    double masked(int n, int m) {
                        int product = n * m;
                        return (product & 255) / 255.0;
                    }
                }
                """)).containsExactly(3);
    }

    @Test
    public void checksWideningOfAnIntProductButSkipsGuardedTermsAndRealCoefficients() {
        assertThat(RuleTests.lines(new IntOverflowBeforeLongRule(), """
                class Stats {
                    double score(int samples, int successes, int total) {
                        return (double) (samples * successes) / total;
                    }
                    double next(int value) {
                        if (value == Integer.MAX_VALUE) {
                            return 0;
                        }
                        return value + 1;
                    }
                    double evaluate(double[] coefficients) {
                        double sum = 0;
                        for (int i = 1; i < coefficients.length; i++) {
                            sum = sum + (i - 1) * coefficients[i];
                        }
                        return sum;
                    }
                }
                """)).containsExactly(3);
    }

    @Test
    public void distinguishesAllBitsAndActualSignBitFromPositiveBits() {
        assertThat(RuleTests.lines(new SignedMaskRule(), """
                class Bits {
                    long unsigned(int word) {
                        return word & 0xFFFF_FFFF;
                    }
                    long low(long bits) {
                        return 0xffffffff & bits;
                    }
                    boolean sign(int word, long bits) {
                        boolean a = (word & 0x80000000) > 0;
                        boolean b = 0 < (bits & (1L << 63));
                        boolean c = (word & (1 << 31)) <= 0;
                        boolean d = (word & 0x80) > 0;
                        boolean e = (bits & 0x80000000L) > 0;
                        boolean f = (word & 0xffffffffL) > 0;
                        boolean g = (word & 0x80000000) != 0;
                        return (bits & 0x80000000) > 0;
                    }
                    int narrow(long value) {
                        return (int) (value & 0xffffffff);
                    }
                }
                """)).containsExactly(3, 6, 9, 10, 11);
    }

    @Test
    public void preservesOffsetsThroughStableLocalAliasesAndEarlyReturns() {
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), """
                class CodePoints {
                    void pairs(char[] word) {
                        int n = word.length;
                        int last = n - 1;
                        for (int i = 0; i < n; i++) {
                            if (i == last) {
                                return;
                            }
                            process(word[i], word[i + 1]);
                        }
                    }
                    void bad(char[] word) {
                        int n = word.length;
                        int last = n - 1;
                        for (int i = 0; i <= last; i++) {
                            process(word[i], word[i + 1]);
                        }
                    }
                }
                """)).containsExactly(16);
    }

    @Test
    public void comparesArrayAccessAndBothSidesOfGuardsUsingTheSameOffset() {
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), """
                class Scan {
                    int next(int[] a, int i) {
                        if (a.length + 1 > i) {
                            return a[i + 1];
                        }
                        return 0;
                    }
                    int second(int[] a, int i) {
                        if (i + 1 <= a.length) {
                            return a[1 + i];
                        }
                        return 0;
                    }
                    int checked(int[] a, int i) {
                        if (a.length - 1 > i) {
                            return a[i + 1];
                        }
                        return 0;
                    }
                    int nested(int[] a, int i) {
                        if (i < a.length) {
                            if (i + 1 == a.length) {
                                return 0;
                            }
                            return a[i + 1];
                        }
                        return 0;
                    }
                }
                """)).containsExactly(4, 10);
    }
}

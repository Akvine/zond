package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.logical.DuplicateConditionRule;
import ru.akvine.zond.rules.logical.IndexWithoutLengthCheckRule;
import ru.akvine.zond.rules.logical.SwitchFallThroughRule;

import static org.assertj.core.api.Assertions.assertThat;

public class BoundaryRegressionAccuracyTest {
    @Test
    public void detectsTwoMissingBreaksBetweenNumberedStores() {
        String code = """
                class Slots {
                    int first, second, third;
                    void store(int id, int value) {
                        switch (id) {
                            case 3:
                                this.third = value;
                            case 2:
                                this.second = value;
                            case 1:
                                this.first = value;
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new SwitchFallThroughRule(), code)).containsExactly(6, 8);
        assertThat(RuleTests.lines(new SwitchFallThroughRule(), code.replace("= value;", "= value; break;"))).isEmpty();
    }

    @Test
    public void preservesIntentionalCascadesAndComments() {
        assertThat(RuleTests.lines(new SwitchFallThroughRule(), """
                class Mask {
                    int bits(int count) {
                        int mask = 0;
                        switch (count) {
                            case 4: mask = 8; // falls through
                            case 3: mask = 7; break;
                            case 2: mask |= 2;
                            case 1: mask |= 1;
                        }
                        switch (count) {
                            case 2: mask = mask ^ 2;
                            case 1: mask = mask ^ 1;
                        }
                        return mask;
                    }
                }
                """)).isEmpty();
    }

    @Test
    public void distinguishesArgumentUnpackingFromOverwritingASlot() {
        String code = """
                class Arguments {
                    String user, host, port;
                    void read(String[] args) {
                        switch (args.length) {
                            case 3: port = args[2];
                            case 2: host = args[1];
                            case 1: user = args[0];
                        }
                    }
                }
                """;
        SwitchFallThroughRule rule = new SwitchFallThroughRule();
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("port =", "host ="))).containsExactly(5);
        assertThat(RuleTests.lines(rule, code.replace("args[2]", "args[1]"))).containsExactly(5);
    }

    @Test
    public void detectsAbsorptionWithShortCircuitAndParentheses() {
        String code = """
                class Tags {
                    boolean matches(String tag, boolean last, int n) {
                        if ("td".equals(tag) || ("td".equals(tag) && !last)) { return true; }
                        if (n > 1 && ((n > 1) || last)) { return true; }
                        return last || (last && n == 1);
                    }
                }
                """;
        assertThat(RuleTests.lines(new DuplicateConditionRule(), code)).containsExactly(3, 4, 5);
    }

    @Test
    public void ignoresChangingOperandsAndSharedSubexpressions() {
        assertThat(RuleTests.lines(new DuplicateConditionRule(), """
                class Tags {
                    volatile boolean active;
                    boolean test(String tag, boolean last, boolean first) {
                        if ("td".equals(tag) || "th".equals(tag) && !last) { return true; }
                        if (active || active && last) { return false; }
                        if (next() || next() && last) { return false; }
                        if (first || (last && first)) { return true; }
                        return (first && last) || (first && !last);
                    }
                    boolean next() { return false; }
                }
                """)).isEmpty();
    }

    @Test
    public void includesLengthAliasAndReversedGuard() {
        String code = """
                class Reader {
                    int read(int[] data, int index) {
                        final int limit = data.length;
                        if (index <= limit) {
                            return data[index];
                        }
                        return 0;
                    }
                }
                """;
        IndexWithoutLengthCheckRule rule = new IndexWithoutLengthCheckRule();
        assertThat(RuleTests.lines(rule, code)).containsExactly(5);
        assertThat(RuleTests.lines(rule, code.replace("index <= limit", "data.length >= index"))).containsExactly(5);
        assertThat(RuleTests.lines(rule, code.replace("index <= limit", "index < limit"))).isEmpty();
    }

    @Test
    public void followsForLoopAndExitGuard() {
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), """
                class Reader {
                    int sum(int[] a, int j) {
                        int value = 0;
                        for (int i = 0; i <= a.length; i++) {
                            value += a[i];
                        }
                        if (j > a.length) { return value; }
                        return value + a[j];
                    }
                }
                """)).containsExactly(5, 8);
    }

    @Test
    public void excludesStrictGuardsMutationsAndOtherArrays() {
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), """
                class Safe {
                    int f(int[] a, int[] b, int i) {
                        int upper = a.length;
                        upper--;
                        if (i <= upper) { return a[i]; }
                        if (i <= b.length) { return a[i]; }
                        if (i > 0 && i <= a.length) { return a[i - 1]; }
                        if (i <= a.length && i <= a.length - 1) { return a[i]; }
                        if (i <= a.length && i + 1 <= a.length) { return a[i]; }
                        if (i == a.length) { return -1; }
                        return i <= a.length ? a[i] : 0;
                    }
                    int clamp(int[] a, int i) {
                        if (i <= a.length) {
                            i--;
                            return a[i];
                        }
                        return 0;
                    }
                    int changed(int[] a, int i) {
                        int max = a.length;
                        a = new int[max + 1];
                        return i <= max ? a[i] : 0;
                    }
                    int early(int[] a, int i) {
                        if (i >= a.length) { return -1; }
                        return i <= a.length ? a[i] : 0;
                    }
                }
                """)).isEmpty();
    }
}

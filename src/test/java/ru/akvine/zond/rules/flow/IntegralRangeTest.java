package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.BinaryExpr.Operator;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.github.javaparser.ast.expr.BinaryExpr.Operator.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

class IntegralRangeTest {
    @Test
    public void holesAndBoundsSurviveUnionAndIntersection() {
        IntegralRange all = IntegralRange.full(true);
        IntegralRange middle = all.excluding(Long.MIN_VALUE).excluding(Long.MAX_VALUE).excluding(0);
        assertThat(middle.min()).isEqualTo(Long.MIN_VALUE + 1);
        assertThat(middle.max()).isEqualTo(Long.MAX_VALUE - 1);
        assertThat(middle.contains(0)).isFalse();
        assertThat(middle.intersect(IntegralRange.constant(0, false))).isNull();
        assertThat(middle.union(IntegralRange.constant(0, false)))
                .isEqualTo(IntegralRange.of(Long.MIN_VALUE + 1, Long.MAX_VALUE - 1, true));
    }

    @Test
    public void exceedingBudgetNeverDropsFeasibleValues() {
        IntegralRange set = IntegralRange.constant(-50, false);
        for (int i = -48; i <= 50; i += 2) {
            set = set.union(IntegralRange.constant(i, false));
        }
        for (int i = -50; i <= 50; i += 2) {
            assertThat(set.contains(i)).isTrue();
        }
        IntegralRange widened = IntegralRange.constant(0, true).widen(IntegralRange.of(0, 1, true));
        assertThat(widened).isEqualTo(IntegralRange.of(0, Long.MAX_VALUE, true));
    }

    @Test
    public void arithmeticEnclosesJavaResultsAtBothWidths() {
        for (boolean wide : List.of(false, true)) {
            long min = IntegralRange.full(wide).min();
            long max = IntegralRange.full(wide).max();
            long[] samples = {min, min + 1, -64, -2, -1, 0, 1, 2, 31, 32, 63, 64, max - 1, max};
            for (int i = 0; i < samples.length; i++) {
                for (int j = 0; j < samples.length; j++) {
                    checkArithmetic(samples, i, i, j, j, wide);
                    checkArithmetic(samples, i, Math.min(i + 2, samples.length - 1),
                            j, Math.min(j + 2, samples.length - 1), wide);
                }
            }
        }
    }

    private void checkArithmetic(long[] samples, int a, int b, int c, int d, boolean wide) {
        IntegralRange left = IntegralRange.of(samples[a], samples[b], wide);
        IntegralRange right = IntegralRange.of(samples[c], samples[d], wide);
        for (Operator operator : List.of(PLUS, MINUS, MULTIPLY, DIVIDE, REMAINDER, BINARY_AND, BINARY_OR, XOR,
                LEFT_SHIFT, SIGNED_RIGHT_SHIFT, UNSIGNED_RIGHT_SHIFT)) {
            IntegralRange result = left.arithmetic(operator, right);
            for (int i = a; i <= b; i++) {
                for (int j = c; j <= d; j++) {
                    long x = samples[i];
                    long y = samples[j];
                    if (y == 0 && (operator == DIVIDE || operator == REMAINDER)) {
                        continue;
                    }
                    long expected = wide ? calculate(x, operator, y) : calculate((int) x, operator, (int) y);
                    if (result.wide() != wide || !result.contains(expected)) {
                        fail(x + " " + operator + " " + y + " = " + expected + " outside " + result);
                    }
                }
            }
        }
    }

    private int calculate(int a, Operator operator, int b) {
        return switch (operator) {
            case PLUS -> a + b;
            case MINUS -> a - b;
            case MULTIPLY -> a * b;
            case DIVIDE -> a / b;
            case REMAINDER -> a % b;
            case BINARY_AND -> a & b;
            case BINARY_OR -> a | b;
            case XOR -> a ^ b;
            case LEFT_SHIFT -> a << b;
            case SIGNED_RIGHT_SHIFT -> a >> b;
            case UNSIGNED_RIGHT_SHIFT -> a >>> b;
            default -> throw new AssertionError(operator);
        };
    }

    private long calculate(long a, Operator operator, long b) {
        return switch (operator) {
            case PLUS -> a + b;
            case MINUS -> a - b;
            case MULTIPLY -> a * b;
            case DIVIDE -> a / b;
            case REMAINDER -> a % b;
            case BINARY_AND -> a & b;
            case BINARY_OR -> a | b;
            case XOR -> a ^ b;
            case LEFT_SHIFT -> a << b;
            case SIGNED_RIGHT_SHIFT -> a >> b;
            case UNSIGNED_RIGHT_SHIFT -> a >>> b;
            default -> throw new AssertionError(operator);
        };
    }
}

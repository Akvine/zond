package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.AbsOfHashCodeRule;
import ru.akvine.zond.rules.logical.PositiveFloatingMinimumRule;
import ru.akvine.zond.rules.logical.WidenedFloatDecimalRule;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class FloatingBoundsPrecisionTest {
    private static final String LIMITS = """
            import java.math.BigDecimal;
            class Limits {
                public Number clamp(BigDecimal amount, BigDecimal other) {
                    BigDecimal upper = BigDecimal.valueOf(%1$s.MAX_VALUE);
                    BigDecimal lower = BigDecimal.valueOf(%1$s.MIN_VALUE);
                    if (upper.compareTo(amount) <= 0) { return %1$s.MAX_VALUE; }
                    if (lower.compareTo(amount) >= 0) { return %1$s.MIN_VALUE; }
                    return amount;
                }
            }
            """;

    @Test
    public void positiveMinimumIsNotTheNegativeLimitOnJdk() {
        assertThat(Math.clamp(-2.0, Double.MIN_VALUE, Double.MAX_VALUE)).isPositive();
        assertThat(Math.clamp(-2.0, -Double.MAX_VALUE, Double.MAX_VALUE)).isEqualTo(-2.0);
        assertThat(Float.MIN_VALUE).isPositive();
        assertThat(Math.abs(Integer.MIN_VALUE)).isNegative();
        assertThat(Math.abs((long) Integer.MIN_VALUE)).isPositive();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Float", "Double"})
    public void identifiesPairedLowerAndUpperBoundsForTheSameNumber(String type) {
        PositiveFloatingMinimumRule rule = new PositiveFloatingMinimumRule();
        String source = LIMITS.formatted(type);
        assertThat(rule.checkContext(sample(source))).hasSize(1);
        assertThat(new WidenedFloatDecimalRule().checkContext(sample(source))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("lower.compareTo(amount)", "lower.compareTo(other)"))))
                .isEmpty();
        assertThat(rule.checkContext(sample(source.replace("return " + type + ".MIN_VALUE;", "return 0;")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace(type + ".MIN_VALUE", "-" + type + ".MAX_VALUE")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("java.math", "domain")))).isEmpty();
    }

    @Test
    public void distinguishesPositiveThresholdsAndCustomTypes() {
        String source = """
                class Limits {
                    public double fit(double input) {
                        if (input < Double.MIN_VALUE) { return Double.MIN_VALUE; }
                        return input;
                    }
                    public double positive(double input) {
                        if (input <= 0) { return 1; }
                        return Math.clamp(input, Double.MIN_VALUE, Double.MAX_VALUE);
                    }
                    public double bounded(double input) {
                        return Math.clamp(input, Double.MIN_VALUE, Double.MAX_VALUE);
                    }
                }
                """;
        PositiveFloatingMinimumRule rule = new PositiveFloatingMinimumRule();
        assertThat(rule.checkContext(sample(source))).hasSize(1);
        assertThat(rule.checkContext(sample("import custom.Double; " + source))).isEmpty();
    }

    @Test
    public void tracksMinimumAndHashAliasesButHonorsWideningAndGuards() {
        String source = """
                class Limits {
                    public void compute(String value) {
                        int minimum = Integer.MIN_VALUE;
                        long widened = Integer.MIN_VALUE;
                        Math.abs(minimum);
                        Math.abs(widened);
                        Math.abs((long)Integer.MIN_VALUE);
                        Math.abs(Long.MIN_VALUE);
                        StrictMath.abs(Integer.MIN_VALUE);
                        Math.abs(-2147483648L);
                        int hash = value.hashCode();
                        int bucket = Math.abs(hash) % 17;
                        int balanced = Math.abs(hash) % 16;
                        if (hash == Integer.MIN_VALUE) { return; }
                        Math.abs(hash);
                        long extended = value.hashCode();
                        double decimal = Long.MIN_VALUE;
                        Math.abs(extended);
                        Math.abs(decimal);
                    }
                }
                """;
        assertThat(RuleTests.lines(new AbsOfHashCodeRule(), source)).containsExactly(5, 8, 9, 12);
    }
}

package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.BigDecimalDivideRule;
import ru.akvine.zond.rules.logical.BigDecimalMisuseRule;
import ru.akvine.zond.rules.logical.ExactDecimalArithmeticRule;
import ru.akvine.zond.rules.logical.InvalidDecimalInputRule;
import ru.akvine.zond.rules.logical.LossyDecimalConversionRule;
import ru.akvine.zond.rules.logical.WidenedFloatDecimalRule;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class DecimalArithmeticPrecisionTest {
    private static final String METHOD = """
            import java.math.*;
            class Invoice {
                public Object calculate(BigDecimal incoming) {
                    %s
                }
            }
            """;

    @Test
    public void verifiesOutcomesAgainstJdk() {
        assertThat(new BigDecimal(-1.5)).isEqualByComparingTo("-1.5");
        assertThat(new BigDecimal(-1.1)).isNotEqualByComparingTo("-1.1");
        assertThat(BigDecimal.valueOf(0.1f)).isNotEqualByComparingTo("0.1");
        assertThat(BigDecimal.valueOf(0.5f)).isEqualByComparingTo("0.5");
        assertThat(new BigDecimal("0.123").divide(new BigDecimal("2.50"))).isEqualByComparingTo("0.0492");
        assertThatThrownBy(() -> BigDecimal.ONE.divide(BigDecimal.valueOf(7), MathContext.UNLIMITED))
                .isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> new BigDecimal("2.35").setScale(1, RoundingMode.UNNECESSARY))
                .isInstanceOf(ArithmeticException.class);
        BigDecimal large = new BigDecimal("9223372036854775808");
        assertThat(large.longValue()).isEqualTo(Long.MIN_VALUE);
        assertThatThrownBy(large::longValueExact).isInstanceOf(ArithmeticException.class);
        assertThat(new BigDecimal(2.55).setScale(1, RoundingMode.HALF_UP)).isEqualByComparingTo("2.5");
        assertThat(BigDecimal.valueOf(2.55).setScale(1, RoundingMode.HALF_UP)).isEqualByComparingTo("2.6");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.01", "-100", "0.125", "2.50", "1E+2", "1.25E-2", "0.00000000002", "1000"})
    public void unknownNumeratorDoesNotMakeEveryDivisionRisky(String denominator) {
        String code = METHOD.formatted("BigDecimal alias = new BigDecimal(\"" + denominator
                + "\"); return incoming.divide(alias);");
        assertThat(RuleTests.lines(new BigDecimalDivideRule(), code)).isEmpty();
        assertThat(new ExactDecimalArithmeticRule().checkContext(sample(code))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "incoming.divide(BigDecimal.ZERO)", "incoming.remainder(new BigDecimal(\"0.00\"))",
            "incoming.divideToIntegralValue(BigDecimal.ZERO)", "incoming.divideAndRemainder(BigDecimal.ZERO)",
            "BigDecimal.ONE.divide(BigDecimal.valueOf(7), MathContext.UNLIMITED)",
            "BigDecimal.ONE.divide(BigDecimal.valueOf(3), new MathContext(4, RoundingMode.UNNECESSARY))",
            "new BigDecimal(\"2.005\").movePointRight(2).setScale(0)",
            "BigDecimal.valueOf(103,2).setScale(1)", "BigDecimal.valueOf(3.14).setScale(1, RoundingMode.UNNECESSARY)",
            "BigDecimal.valueOf(127).add(BigDecimal.ONE).byteValueExact()",
            "new BigDecimal(\"-2147483649\").intValueExact()", "new BigDecimal(\"-0.1\").toBigIntegerExact()"
    })
    public void distinguishesGuaranteedFailureFromAnUnprovenRisk(String expression) {
        String source = METHOD.formatted("return " + expression + ";");
        ExactDecimalArithmeticRule rule = new ExactDecimalArithmeticRule();
        assertThat(rule.checkContext(sample(source))).hasSize(1);
        assertThat(RuleTests.lines(new BigDecimalDivideRule(), source)).isEmpty();
        assertThat(rule.checkContext(sample(METHOD.formatted(
                "try { return " + expression + "; } catch (ArithmeticException expected) { return null; }"))))
                .isEmpty();
        assertThat(rule.checkContext(sample(METHOD.formatted(
                "if (false) { return " + expression + "; } return null;")))).isEmpty();
    }

    @Test
    public void exactUnknownAndConfiguredRoundingRemainDistinct() {
        String code = METHOD.formatted("""
                BigDecimal divisor = BigDecimal.valueOf(3);
                incoming.divide(divisor);
                incoming.divide(divisor, MathContext.UNLIMITED);
                incoming.divide(divisor, MathContext.DECIMAL128);
                incoming.divide(divisor, 2, RoundingMode.HALF_UP);
                try { incoming.divide(divisor); } catch (ArithmeticException rejected) { return null; }
                return BigDecimal.valueOf(9).divide(divisor);
                """);
        assertThat(RuleTests.lines(new BigDecimalDivideRule(), code)).containsExactly(5, 6);
        assertThat(new ExactDecimalArithmeticRule().checkContext(sample(code))).isEmpty();
        assertThat(RuleTests.lines(new BigDecimalDivideRule(), code.replace("java.math.*", "billing.BigDecimal")))
                .isEmpty();
    }

    @Test
    public void protectsAnalysisFromExtremeInputAndKeepsFieldInitializers() {
        String code = """
                import java.math.*;
                class Invoice {
                    private final BigDecimal tax = new BigDecimal("1e999999999").setScale(2);
                    private final BigDecimal max = new BigDecimal("1e-999999999").movePointRight(2).setScale(1);
                    private final BigDecimal zero = BigDecimal.ZERO;
                    private final BigDecimal bad = BigDecimal.ONE.divide(zero);
                    private final BigDecimal huge = BigDecimal.ONE.divide(BigDecimal.TEN, 999999999, RoundingMode.DOWN);
                    private final BigDecimal unknown = BigDecimal.valueOf(1, Integer.MIN_VALUE).setScale(0);
                }
                """;
        assertThat(new ExactDecimalArithmeticRule().checkContext(sample(code))).singleElement()
                .satisfies(issue -> assertThat(issue.line()).isEqualTo(6));
        assertThat(new InvalidDecimalInputRule().checkContext(sample(code))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"byte", "short", "int", "long"})
    public void detectsFractionalLossAndOverflowForEveryWidth(String type) {
        LossyDecimalConversionRule rule = new LossyDecimalConversionRule();
        String source = METHOD.formatted("""
                BigDecimal price = new BigDecimal("12.34");
                BigDecimal cents = price.movePointRight(2);
                price.%1$sValue();
                price.setScale(0, RoundingMode.DOWN).%1$sValue();
                new BigDecimal("9223372036854775809").%1$sValue();
                incoming.%1$sValue();
                return new BigDecimal("12.00").%1$sValue();
                """.formatted(type));
        assertThat(rule.checkContext(sample(source))).hasSize(2);
        assertThat(rule.checkContext(sample(source.replace("java.math.*", "invoice.BigDecimal")))).isEmpty();
    }

    @Test
    public void respectsConstantsAcrossLocalsAndNormalizedScale() {
        String code = METHOD.formatted("""
                double exact = -1.50;
                float approximate = +0.1f;
                new BigDecimal(exact);
                new BigDecimal(approximate);
                new BigDecimal(Double.NaN);
                BigDecimal a = incoming.stripTrailingZeros();
                BigDecimal b = BigDecimal.valueOf(200, 2).stripTrailingZeros();
                a.equals(b);
                new BigDecimal("1.0").equals(new BigDecimal("1.000"));
                new BigDecimal("1.0").equals(new BigDecimal("2.000"));
                return BigDecimal.valueOf(approximate);
                """);
        assertThat(RuleTests.lines(new BigDecimalMisuseRule(), code)).containsExactly(7, 12);
        assertThat(new InvalidDecimalInputRule().checkContext(sample(code))).hasSize(1);
        assertThat(new WidenedFloatDecimalRule().checkContext(sample(code))).hasSize(1);
    }

    @Test
    public void distinguishesInvalidSyntaxAndSpecialValuesFromOrdinaryInput() {
        InvalidDecimalInputRule rule = new InvalidDecimalInputRule();
        for (String expression : List.of("new BigDecimal(\"1,25\")", "BigDecimal.valueOf(Double.NaN)",
                "new BigDecimal(Double.POSITIVE_INFINITY)", "new BigDecimal(\" --\")",
                "new java.math.BigDecimal(\"1e\", MathContext.DECIMAL64)")) {
            assertThat(rule.checkContext(sample(METHOD.formatted("return " + expression + ";")))).hasSize(1);
            assertThat(rule.checkContext(sample(METHOD.formatted(
                    "try { return " + expression + "; } catch (NumberFormatException expected) { return null; }"))))
                    .isEmpty();
        }
        assertThat(rule.checkContext(sample(METHOD.formatted("return new BigDecimal(\"+1.50E-4\");")))).isEmpty();
        assertThat(rule.checkContext(sample(METHOD.formatted("return new domain.BigDecimal(\"X\");")))).isEmpty();
    }
}

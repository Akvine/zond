package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.InconsistentRoundingModeRule;
import ru.akvine.zond.rules.logical.MoneyCurrencyMismatchRule;
import ru.akvine.zond.rules.logical.MoneyInFloatingPointRule;
import ru.akvine.zond.rules.logical.NegativeAmountNotHandledRule;
import ru.akvine.zond.rules.logical.PercentageScaleMismatchRule;
import ru.akvine.zond.rules.logical.PrematureRoundingRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class MoneyOperationPrecisionTest {
    private static final String METHOD = """
            import java.math.*;
            class Invoice {
                public BigDecimal calculate(BigDecimal amount, BigDecimal tax) {
                    %s
                }
            }
            """;

    @Test
    public void suppressesOnlyExactFixedTestDataWithoutArithmetic() {
        String source = """
                class PayData {
                    public static final Double ORDER_TOTAL_AMOUNT = 1135.30;
                    public static final Double PRODUCT_PRICE_1 = 123.45;
                    public static final Double PRODUCT_PRICE_2 = 321.00;
                    public static final Double PRODUCT_PRICE_3 = 160.50;
                    public static final double PRODUCT_PRICE_4 = 100.00;
                    public double price = 3.5;
                    public double net(double discount) { return PRODUCT_PRICE_4 * discount; }
                }
                """;
        MoneyInFloatingPointRule rule = new MoneyInFloatingPointRule();
        List<Violation> test = RuleTests.check(rule, Path.of("src/test/java/PayData.java"), source);
        assertThat(test).extracting(Violation::line).containsExactly(2, 3, 6, 7);
        assertThat(RuleTests.lines(rule, source)).containsExactly(2, 3, 4, 5, 6, 7);
    }

    @ParameterizedTest
    @ValueSource(strings = {"add", "subtract", "isGreaterThan", "isGreaterThanOrEqualTo", "isLessThan",
            "isLessThanOrEqualTo", "isEqualTo"})
    public void followsCurrencyCodesButDoesNotFlagOrdinaryOrdering(String method) {
        MoneyCurrencyMismatchRule rule = new MoneyCurrencyMismatchRule();
        String code = """
                import javax.money.*;
                import org.javamoney.moneta.Money;
                class Invoice {
                    private static final String MAIN = "USD";
                    public Object compare() {
                        CurrencyUnit unit = Monetary.getCurrency(MAIN);
                        Money amount = Money.of(100, unit);
                        Money alias = amount;
                        Money price = Money.of(4, "EUR");
                        return alias.multiply(2).%s(price);
                    }
                }
                """.formatted(method);
        assertThat(rule.checkContext(sample(code))).hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("EUR", "USD")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("." + method + "(price)", ".compareTo(price)")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("org.javamoney.moneta", "domain")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("return alias", "alias = load(); return alias")))).isEmpty();
    }

    @Test
    public void distinguishesRoundingOfIntermediateAmountsFromMinorUnitConversion() {
        PrematureRoundingRule rule = new PrematureRoundingRule();
        String expression = "amount.setScale(2,RoundingMode.HALF_UP)";
        String tax = METHOD.formatted("BigDecimal rounded = " + expression + "; return rounded.multiply(tax);");
        assertThat(rule.checkContext(sample(tax))).hasSize(1);
        assertThat(rule.checkContext(sample(tax.replace("amount.setScale", "new BigDecimal(\"1.20\").setScale"))))
                .isEmpty();
        String scale = METHOD.formatted("return " + expression + ".multiply(BigDecimal.valueOf(100)).longValueExact();")
                .replace("public BigDecimal", "public long");
        assertThat(rule.checkContext(sample(scale))).isEmpty();
        assertThat(rule.checkContext(sample(scale.replace("100", "123")))).hasSize(1);
        assertThat(rule.checkContext(sample(tax.replace("return rounded", "rounded = tax; return rounded")))).isEmpty();
        assertThat(rule.checkContext(sample(tax.replace("java.math.*", "billing.BigDecimal")))).isEmpty();
    }

    @Test
    public void usesSameAmountScaleAndActualRoundingModes() {
        String source = METHOD.formatted("""
                final int scale = 2;
                BigDecimal saved = amount;
                RoundingMode rounded = RoundingMode.HALF_UP;
                register(saved.setScale(scale, rounded));
                return amount.setScale(2, RoundingMode.DOWN);
                """);
        InconsistentRoundingModeRule rule = new InconsistentRoundingModeRule();
        assertThat(rule.checkContext(sample(source))).hasSize(1);
        assertThat(rule.checkContext(sample(source.replace("HALF_UP", "DOWN")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("scale = 2", "scale = 3")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("return amount", "amount = tax; return amount")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("amount;", "tax;")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("register(", "if (amount != null) { register(")
                .replace("return amount", "return tax; } else { return amount").replace("DOWN);", "DOWN); }")))).isEmpty();
    }

    @Test
    public void percentConversionFollowsResultAndUsesActualScale() {
        PercentageScaleMismatchRule rule = new PercentageScaleMismatchRule();
        String body = "BigDecimal feePercent = BigDecimal.valueOf(15); BigDecimal fee = amount.multiply(feePercent);";
        String raw = METHOD.formatted(body + " return fee;");
        assertThat(rule.checkContext(sample(raw))).hasSize(1);
        assertThat(rule.checkContext(sample(raw.replace("amount.multiply(feePercent)", "feePercent.multiply(amount)"))))
                .hasSize(1);
        for (String conversion : List.of("fee.movePointLeft(2)", "fee.scaleByPowerOfTen(-2)",
                "fee.divide(BigDecimal.valueOf(100))", "fee.multiply(new BigDecimal(\"0.01\"))")) {
            assertThat(rule.checkContext(sample(METHOD.formatted(body + " return " + conversion + ";"))))
                    .as(conversion).isEmpty();
        }
        assertThat(rule.checkContext(sample(raw.replace("15", "15,2")))).isEmpty();
        assertThat(rule.checkContext(sample(raw.replace("return fee;", "return fee.divide(BigDecimal.TEN);"))))
                .hasSize(1);
        assertThat(rule.checkContext(sample(raw.replace("BigDecimal fee =", "feePercent = tax; BigDecimal fee ="))))
                .isEmpty();
    }

    @Test
    public void positiveAndNonnegativeContractsDifferForZero() {
        NegativeAmountNotHandledRule rule = new NegativeAmountNotHandledRule();
        String code = """
                import java.math.BigDecimal;
                class Invoice {
                    public void debit(@Positive BigDecimal amount) {}
                    public void credit(@PositiveOrZero BigDecimal amount) {}
                    public void apply() {
                        BigDecimal zero = BigDecimal.ZERO;
                        BigDecimal loss = BigDecimal.ONE.negate();
                        debit(zero);
                        credit(zero);
                        debit(loss);
                        credit(loss);
                        if (false) { debit(loss); }
                    }
                }
                """;
        assertThat(rule.checkContext(sample(code))).extracting(Violation::line).containsExactlyInAnyOrder(8, 10, 11);
    }
}

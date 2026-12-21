package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.MoneyInFloatingPointRule;
import ru.akvine.zond.rules.performance.IdentityGenerationRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class MoneyAndIdentityPrecisionTest {
    @Test
    public void onlyDedicatedComparisonDeltasAreExempt() {
        String code = """
                class Payments {
                    private static final double AMOUNT_TOLERANCE = 0.0001;
                    private static final double PRICE_EPSILON = 0.0001;
                    private static final double FEE_TOLERANCE = 1.0;
                    public void compare(double a, double b) {
                        DoubleMath.fuzzyEquals(a, b, AMOUNT_TOLERANCE);
                        DoubleMath.fuzzyCompare(a, b, PRICE_EPSILON);
                        charge(PRICE_EPSILON);
                        DoubleMath.fuzzyEquals(FEE_TOLERANCE, b, 0.05);
                    }
                }
                """;
        assertThat(RuleTests.lines(new MoneyInFloatingPointRule(), code)).containsExactly(3, 4);
    }

    @Test
    public void methodLocalsAndSeparateQuantitiesDoNotExemptPaymentAmounts() {
        String code = """
                class Payment {
                    private double amount;
                    public void pay() { long price = 0; }
                }
                class Cart {
                    private Long price;
                    private int quantity;
                    private Double amount;
                }
                """;
        assertThat(RuleTests.lines(new MoneyInFloatingPointRule(), code)).containsExactly(2, 8);
    }

    @Test
    public void typedStreamElementIsMappedToQuantityWithSeparatePriceAndTotal() {
        Map<String, String> files = Map.of("Order.java", """
                class Order { private List<@Valid Line> lines; }
                class Line { private Double amount; }
                """, "Article.java", """
                class Article { private Long price; private Long totalPrice; private Double amount; }
                """, "Mapper.java", """
                class Mapper {
                    public List<Article> items(Order order) {
                        return order.getLines().stream()
                            .map(line -> new Article().setId(line.getId()).setAmount(line.getAmount())).toList();
                    }
                }
                """);
        assertThat(RuleTests.checkProject(new MoneyInFloatingPointRule(), files)).isEmpty();
    }

    @Test
    public void inconsistentTransfersRetainTheMonetaryRisk() {
        String code = """
                class Line { private Double amount; }
                class Article { private Long price; private Long totalPrice; private Double amount; }
                class Mapper {
                    public void copy(Line line, Article item, Payment payment) {
                        item.setAmount(line.getAmount());
                        payment.setAmount(line.getAmount());
                    }
                }
                """;
        assertThat(RuleTests.lines(new MoneyInFloatingPointRule(), code)).containsExactly(1);
    }

    @Test
    public void onlyActualIdentityStrategyCounts() {
        String code = """
                @Entity class Bill {
                    @GeneratedValue(generator = "IDENTITY") private Long external;
                    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "IDENTITY") private Long ordered;
                    @GeneratedValue(strategy = IDENTITY) private Long id;
                }
                """;
        assertThat(RuleTests.lines(new IdentityGenerationRule(), code)).containsExactly(4);
    }

    @Test
    public void negativeFixtureAndOrdinaryTestEntityHaveDifferentPurpose() {
        String code = """
                class MappingTest {
                    @Test public void unsupported() {
                        assertThrows(IllegalArgumentException.class, () -> read(Bad.class));
                    }
                    private static class Bad {
                        @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
                    }
                    public static class Invoice {
                        @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
                        private double price;
                    }
                }
                """;
        Path path = Path.of("src/test/java/MappingTest.java");
        List<Violation> generated = RuleTests.check(new IdentityGenerationRule(), path, code);
        assertThat(generated).extracting(Violation::line).containsExactly(9);
        assertThat(generated.getFirst().confidence()).isEqualTo(Confidence.SUSPICION);
        assertThat(RuleTests.check(new MoneyInFloatingPointRule(), path, code))
                .extracting(Violation::confidence).containsExactly(Confidence.SUSPICION);
    }
}

package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.AmountDistributionRemainderRule;
import ru.akvine.zond.rules.logical.DecimalKeyScaleRule;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class DecimalCollectionsPrecisionTest {
    private static final String LOOKUP = """
            import java.math.BigDecimal;
            import java.util.*;
            class Invoice {
                public boolean retrieve(boolean allow) {
                    Map<BigDecimal,Integer> entries = new HashMap<>();
                    BigDecimal key = new BigDecimal("100.00");
                    BigDecimal lookup = BigDecimal.valueOf(100);
                    entries.put(key, 1);
                    %s
                    return entries.containsKey(lookup);
                }
            }
            """;
    private static final String DISTRIBUTE = """
            import java.math.*;
            import java.util.*;
            class Payouts {
                public List<BigDecimal> split() {
                    final int recipients = 3;
                    BigDecimal total = new BigDecimal("100.00");
                    BigDecimal share = total.divide(BigDecimal.valueOf(recipients), 2, RoundingMode.HALF_UP);
                    %s
                }
            }
            """;
    private static final String LIST = """
            List<BigDecimal> parts = new ArrayList<>();
            for (int i = 0; i < recipients; ++i) {
                parts.add(share);
            }
            %s
            return parts;
            """;

    @Test
    public void verifiesEqualityAndRemainderOnJdk() {
        BigDecimal value = new BigDecimal("100.00");
        Map<BigDecimal, String> original = Map.of(value, "payment");
        assertThat(new HashMap<>(original)).doesNotContainKey(BigDecimal.valueOf(100));
        assertThat(new TreeMap<>(original)).containsKey(BigDecimal.valueOf(100));
        assertThat(value.stripTrailingZeros().scale()).isEqualTo(-2);
        BigDecimal users = BigDecimal.valueOf(3);
        BigDecimal equal = value.divide(users, 2, RoundingMode.HALF_UP);
        assertThat(value.subtract(equal.multiply(users))).isEqualByComparingTo("0.01");
    }

    @ParameterizedTest
    @ValueSource(strings = {"HashMap", "LinkedHashMap", "java.util.concurrent.ConcurrentHashMap"})
    public void missingHashKeyRequiresEvidenceOfDifferentScale(String type) {
        DecimalKeyScaleRule rule = new DecimalKeyScaleRule();
        String code = LOOKUP.formatted("").replace("new HashMap", "new " + type);
        assertThat(rule.checkContext(sample(code))).hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("100.00", "101.00")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("containsKey(lookup)", "containsKey(lookup.setScale(2))"))))
                .isEmpty();
        assertThat(rule.checkContext(sample(code.replace("entries.put(key, 1);", "if (allow) { entries.put(key, 1); }"))))
                .isEmpty();
    }

    @Test
    public void orderedEscapedAndUpdatedKeysAreNotProvenMissing() {
        DecimalKeyScaleRule rule = new DecimalKeyScaleRule();
        for (String step : List.of("entries.put(lookup, 2);", "entries.clear();", "entries.remove(key);",
                "register(entries);", "entries.put(getKey(), 3);", "entries = new HashMap<>();")) {
            assertThat(rule.checkContext(sample(LOOKUP.formatted(step)))).as(step).isEmpty();
        }
        assertThat(rule.checkContext(sample(LOOKUP.formatted("").replace("new HashMap", "new TreeMap")))).isEmpty();
        assertThat(rule.checkContext(sample(LOOKUP.formatted("").replace("new HashMap", "new domain.HashMap")))).isEmpty();
        assertThat(rule.checkContext(sample(LOOKUP.formatted("").replace("entries.containsKey(lookup)",
                "Set.of(key).contains(lookup)")))).hasSize(1);
    }

    @Test
    public void reportsExactMismatchAndRecognizesRedistribution() {
        AmountDistributionRemainderRule rule = new AmountDistributionRemainderRule();
        String source = DISTRIBUTE.formatted(LIST.formatted(""));
        assertThat(rule.checkContext(sample(source))).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("99.99", "100.00", "0.01"));
        assertThat(rule.checkContext(sample(source.replace("100.00", "99.99")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("recipients = 3", "recipients = 4")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("++i", "i += 2")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("parts.add(share);",
                "if (i == 2) { break; } parts.add(share);")))).isEmpty();
        assertThat(rule.checkContext(sample(source.replace("parts.add(share);",
                "parts.add(i == 0 ? share.add(new BigDecimal(\"0.01\")) : share);")))).isEmpty();
        assertThat(rule.checkContext(sample(DISTRIBUTE.formatted(LIST.formatted(
                "parts.set(0, share.add(new BigDecimal(\"0.01\")));"))))).isEmpty();
        assertThat(rule.checkContext(sample(DISTRIBUTE.formatted(
                "return Collections.nCopies(recipients, share);")))).hasSize(1);
        assertThat(rule.checkContext(sample(DISTRIBUTE.formatted(
                "return Collections.nCopies(recipients - 1, share);")))).isEmpty();
    }
}

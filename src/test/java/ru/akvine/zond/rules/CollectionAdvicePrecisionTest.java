package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.RawTypeRule;
import ru.akvine.zond.rules.codesmell.SizeComparedToZeroRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class CollectionAdvicePrecisionTest {
    @Test
    public void preservesPolarityInBothOperandOrders() {
        List<Violation> findings = RuleTests.check(new SizeComparedToZeroRule(), """
                class Checks {
                    void run(List<String> items, Map<String, Integer> map, String value) {
                        if (items.size() > 0) {}
                        if (1 <= items.size()) {}
                        if (map.size() != 0) {}
                        if (0 == map.size()) {}
                        if (value.length() < 1) {}
                        if (1 > items.size()) {}
                        if (items.size() > 1) {}
                        if (0 > map.size()) {}
                    }
                }
                """);
        assertThat(findings).extracting(Violation::line).containsExactly(3, 4, 5, 6, 7, 8);
        assertThat(findings).extracting(Violation::message).satisfiesExactly(
                m -> assertThat(m).contains("!items.isEmpty()"),
                m -> assertThat(m).contains("!items.isEmpty()"),
                m -> assertThat(m).contains("!map.isEmpty()"),
                m -> assertThat(m).contains(" map.isEmpty()"),
                m -> assertThat(m).contains(" value.isEmpty()"),
                m -> assertThat(m).contains(" items.isEmpty()"));
    }

    @Test
    public void requiresCollectionMapOrStringContract() {
        assertThat(RuleTests.lines(new SizeComparedToZeroRule(), """
                import java.security.KeyStore;
                import java.util.Map;
                class Meter {
                    int size() { return 1; }
                    boolean active(Meter meter, KeyStore store, Map<String, Integer> map) throws Exception {
                        return meter.size() != 0
                            && store.size() > 0
                            && map.size() >= 1;
                    }
                }
                """)).containsExactly(8);
    }

    @Test
    public void rawFutureLosesTypeInformationWithoutProvingRuntimeFailure() {
        assertThat(RuleTests.check(new RawTypeRule(), """
                import java.util.*;
                import java.util.concurrent.Future;
                class Work {
                    List<Future> raw;
                    List<Future<?>> typed;
                }
                """)).singleElement().satisfies(finding -> {
            assertThat(finding.line()).isEqualTo(4);
            assertThat(finding.message()).contains("Future").doesNotContain("ClassCastException");
        });
    }
}

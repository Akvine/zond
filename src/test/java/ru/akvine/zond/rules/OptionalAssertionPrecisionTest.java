package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.OptionalMisuseRule;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class OptionalAssertionPrecisionTest {
    private final OptionalMisuseRule rule = new OptionalMisuseRule();

    @Test
    public void strictAssertJProofCoversTheSameValueUntilAWrite() {
        assertThat(RuleTests.lines(rule, """
                import static org.assertj.core.api.Assertions.assertThat;
                class StoreTest {
                    @Test public void load() {
                        Optional<Order> found = repository.findById(id);
                        assertThat(found).as("saved order").isPresent();
                        assertThat(found.get().name()).isEqualTo("name");
                        assertThat(found.get().amount()).isPositive();
                        found = other();
                        found.get();
                        assertThat(found).isNotEmpty();
                        found.get();
                    }
                }
                """)).containsExactly(9);
    }

    @Test
    public void conditionalOtherAndSoftAssertionsDoNotGuaranteePresence() {
        assertThat(RuleTests.lines(rule, """
                import static org.assertj.core.api.Assertions.assertThat;
                class StoreTest {
                    @Test public void load(Optional<Order> found, Optional<Order> other, boolean ready) {
                        softly.assertThat(found).isPresent();
                        found.get();
                        assertThat(other).isPresent();
                        found.get();
                        if (ready) { assertThat(found).isPresent(); }
                        found.get();
                        assertThat(found).isNotNull();
                        found.get();
                        assertThat(found).contains(expected);
                        found.get();
                    }
                }
                """)).containsExactly(5, 7, 9, 11);
    }

    @Test
    public void customAssertionAndRequeryAreNotTrusted() {
        assertThat(RuleTests.lines(rule, """
                import static demo.Custom.assertThat;
                class Test {
                    public void load(Optional<Order> found) {
                        assertThat(found).isPresent();
                        found.get();
                        Assertions.assertThat(store.findById(id)).isPresent();
                        store.findById(id).get();
                    }
                }
                """)).containsExactly(5, 7);
    }

    @Test
    public void testContextChangesGuidanceButKeepsAnUncheckedRead() {
        String code = "class Store { public Object load(Optional<Order> found) { return found.get(); } }";
        Violation test = RuleTests.check(rule, Path.of("src/test/java/Store.java"), code).getFirst();
        assertThat(test.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION);
        assertThat(test.message()).contains("в тесте");
        assertThat(RuleTests.check(rule, code).getFirst().confidenceOrDefault()).isNotEqualTo(Confidence.SUSPICION);
    }
}

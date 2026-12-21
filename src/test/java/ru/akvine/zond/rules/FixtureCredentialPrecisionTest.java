package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.HardcodedCredentialsRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class FixtureCredentialPrecisionTest {
    @Test
    public void distinguishesFixturePasswordsWithoutConcealingIntegrationTokens() {
        HardcodedCredentialsRule rule = new HardcodedCredentialsRule();
        String code = """
                class Fixtures {
                    public static final String VALID_PASSWORD = "sample-value-43";
                    public static final String TOKEN = "sample-value-44";
                }
                """;
        List<Violation> test = RuleTests.check(rule, Path.of("src/test/java/Fixtures.java"), code);
        assertThat(test).extracting(Violation::confidenceOrDefault)
                .containsExactly(Confidence.SUSPICION, Confidence.PROBABLE);
        assertThat(test).extracting(Violation::message).allSatisfy(message -> assertThat(message)
                .contains("тестовых исходниках").doesNotContain("sample-value", "сборку"));
        assertThat(RuleTests.check(rule, Path.of("src/main/java/Fixtures.java"), code))
                .extracting(Violation::confidenceOrDefault)
                .containsExactly(Confidence.PROBABLE, Confidence.PROBABLE);
    }
}

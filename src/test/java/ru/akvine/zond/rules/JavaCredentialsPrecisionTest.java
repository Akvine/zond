package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.HardcodedCredentialsRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class JavaCredentialsPrecisionTest {
    private final HardcodedCredentialsRule rule = new HardcodedCredentialsRule();

    @Test
    public void verifiesKnownApiPositionsRatherThanMatchingEveryArgument() {
        String code = """
                import java.sql.DriverManager;
                import java.net.PasswordAuthentication;
                import org.springframework.http.HttpHeaders;
                class Jobs {
                    public void connect(HttpHeaders headers, String external) throws Exception {
                        DriverManager.getConnection("jdbc:demo", "account", "fixture!49382");
                        DriverManager.getConnection("jdbc:demo", "account", external);
                        new PasswordAuthentication("name", "fixture!49382".toCharArray());
                        headers.setBasicAuth("robot", "fixture!49382");
                        headers.setBearerAuth("fixture!49382");
                        headers.set("Authorization", "Bearer fixture!49382");
                        headers.set("WWW-Authenticate", "Basic");
                        headers.set("Authorization", "Bearer " + external);
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(rule, code);
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(6, 8, 9, 10, 11);
        assertThat(findings).allSatisfy(issue -> {
            assertThat(issue.confidence()).isEqualTo(Confidence.CONFIRMED);
            assertThat(issue.reportMessage()).doesNotContain("fixture", "49382");
        });
    }

    @Test
    public void ignoresDeadBranchesUnstableValuesAndDuplicateConstantUses() {
        String code = """
                class Access {
                    private static final String TOKEN = "fixture!4859";
                    private static final String VALUE = "fixture" + "!4859";
                    public void init(boolean flag) {
                        String value = "fixture!4859";
                        value = System.getenv("OUTSIDE");
                        target.setToken(value);
                        target.setToken(TOKEN);
                        target.setPassword(VALUE);
                        target.setToken(false ? "fixture!4859" : get());
                        target.setToken(flag ? get() : "fixture!4859");
                        props.put("token-ttl", "120");
                        props.put("client-secret", "fixture!4859");
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, code)).containsExactly(2, 9, 11, 13);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "String password = \"учебный Пароль!249\";",
            "String secret = \"fixture\" + \"!4859\";",
            "String apiKey = System.getenv().getOrDefault(\"HEADER\", \"fixture!4859\");",
            "String token = System.getProperty(\"user.token\", \"fixture!4859\");",
            "String token = \"\"\"\nfixture!4859\n\"\"\";",
            "@Value(\"${app.password:${ALTERNATE:fixture!4859}}\") String key;",
            "@ConfigProperty(name=\"tenant.secret\", defaultValue=\"fixture!4859\") String credential;"
    })
    public void reportsLiteralAlternativesWithoutTheirContents(String body) {
        assertThat(RuleTests.check(rule, "class Access { " + body + " }"))
                .singleElement().satisfies(issue -> assertThat(issue.reportMessage())
                        .doesNotContain("fixture", "4859", "учебный", "249", "ALTERNATE"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "@Value(\"${user.password:${ENV}}\") String value;",
            "@Value(\"${user.password:}\") String value;",
            "String token = supplied.orElse(System.getenv(\"TOKEN\"));",
            "String password = System.getProperty(\"user.password\");",
            "String secret = \"${ENV_A}\" + \"${ENV_B}\";",
            "String password = file.getPassword();",
            "String name = System.getProperty(\"user.name\", \"fixture!4859\");",
            "String resetPasswordMessage = \"Retry in 120 seconds\";"
    })
    public void ignoresNonCredentialExpressions(String body) {
        assertThat(RuleTests.check(rule, "class Access { " + body + " }")).isEmpty();
    }
}

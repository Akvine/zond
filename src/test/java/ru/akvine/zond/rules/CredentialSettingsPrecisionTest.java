package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.env.StandardEnvironment;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.SecretInConfigRule;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class CredentialSettingsPrecisionTest {
    private final SecretInConfigRule rule = new SecretInConfigRule();

    @Test
    public void nestedDefaultsAgreeWithSpringAndDoNotDiscloseTheFallback() {
        String fallback = "${ZOND_PRIMARY:${ZOND_SECONDARY:fixture:c9!58}}";
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        assertThat(environment.resolveRequiredPlaceholders(fallback)).isEqualTo("fixture:c9!58");
        List<Violation> findings = inspect("service.client-secret", fallback);
        assertThat(findings).singleElement().satisfies(finding -> {
            assertThat(finding.line()).isEqualTo(4);
            assertThat(finding.message()).contains("запасное", "service.client-secret")
                    .doesNotContain("fixture", "c9!58", "ZOND_SECONDARY");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "${DB_PASS}", "${DB_PASS:}", "${DB_PASS:${NEXT}}", "${DB_PASS:${NEXT:}}", "${DB_PASS:***}",
            "${DB_PASS:ENC(temporary)}", "${DB_PASS:${vault:}}", "${DB_PASS:${NEXT:REPLACE_ME}}",
            "${FIRST}${SECOND}", "${PART_A}-${PART_B}", "${${TENANT}.password}",
            "${DB_PASS:unterminated", "{{ .Values.auth }}", "@db.token@", "$(SECRET_REF)",
            "file:/run/secrets/pass", "vault://bank/db", "/var/run/secrets/pwd", "env:DB_TOKEN",
            "{cipher}obscured", "{bcrypt}$2a$10$nd", "ENC[AES256_GCM,data:dummy]", "${X:${Y:${Z}}}"
    })
    public void noEmbeddedCredential(String value) {
        assertThat(inspect("spring.datasource.password", value)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"mail.smtp.password", "client.secret", "partner.api.key", "credentials[0]",
            "aws.secretAccessKey", "bot-token", "payment.signing-key", "auth.sharedSecret"})
    public void recognizesCredentialKeysAndWeakDefaults(String key) {
        assertThat(inspect(key, "${DB_PASS:fixture7!value}")).hasSize(1);
        assertThat(inspect(key, "${DB_PASS:guest}")).singleElement()
                .extracting(Violation::confidence).isEqualTo(Confidence.SUSPICION);
    }

    @ParameterizedTest
    @ValueSource(strings = {"token-ttl", "spring.security.oauth2.token-uri", "secret-key-ref", "tokenHeader",
            "db.password.min-length", "user.password-hash", "acme.bucket.refill-tokens", "username"})
    public void metadataAndRateLimits(String key) {
        assertThat(inspect(key, "300")).isEmpty();
    }

    public List<Violation> inspect(String key, String value) {
        return rule.checkConfig(new ConfigFile(Path.of("application-prod.properties"),
                List.of(new ConfigProperty(key, value, 4))));
    }
}

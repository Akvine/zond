package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.EmbeddedCredentialRule;
import ru.akvine.zond.rules.security.PersonalDataLoggingRule;
import ru.akvine.zond.rules.security.ResourceCredentialRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;
import ru.akvine.zond.rules.support.privacy.InlineCredentials;
import ru.akvine.zond.rules.support.privacy.PrivateText;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

public class InlineCredentialsPrecisionTest {
    private static final String DEMO = "unitX!41f";
    private final EmbeddedCredentialRule embedded = new EmbeddedCredentialRule();

    @TempDir
    public Path folder;

    public static Stream<Arguments> fragments() {
        return Stream.of(
                arguments("password=%s", "password=%s"),
                arguments("client_secret='%s'", "client_secret='${FROM_ENV}'"),
                arguments("{\"api_key\":\"%s\"}", "{\"api_key\":\"<input>\"}"),
                arguments("{\"passWord\":\"%s\"}", "{\"passWord\":\"${EXTERNAL}\"}"),
                arguments("username=demo password=%s", "username=demo password=***"),
                arguments("Authorization request, X-Api-Key: %s", "X-Api-Key: {0}"),
                arguments("пароль: %s", "пароль: требуется"),
                arguments("<password>%s</password>", "<password>${ENV}</password>"),
                arguments("jdbc:oracle:thin:user/%s@db.invalid:1521:DB", "jdbc:oracle:thin:@server"),
                arguments("curl --user \"demo:%s\" https://db.invalid", "curl -u \"demo:$REF\" https://db.invalid"),
                arguments("tool --password %s", "tool --password --verbose"),
                arguments("tool --client-secret=%s", "tool --client-secret=%EXTERNAL%"),
                arguments("start -Dapp.password=%s", "start -Dapp.password=$REF"),
                arguments("sed -i 's|db.password=.*|db.password=%s|g' settings",
                        "sed -i 's|db.password=.*|db.password=$DB_PASSWORD|g' settings"),
                arguments("exec \"sed -i 's/A_PASSWORD=/A_PASSWORD=%s/g' settings\"",
                        "exec \"sed -i 's/A_PASSWORD=\\\"\\\"/A_PASSWORD=\\\"$ENV\\\"/g' settings\""),
                arguments("sed -i \"/db.password=/c\\db.password=%s\" file",
                        "sed -i \"/db.password=/c\\db.password=$ENV\" file"),
                arguments("sed -i \"s/db\\.password=/db\\.password=%s/g\" config",
                        "sed -i \"s/db\\.password=/db\\.password=$AUTH/g\" config"),
                arguments("sed 's/password=\\\"\\\"/password=\\\"%s\\\"/g' file",
                        "sed 's/password=\\\"\\\"/password=\\\"$AUTH\\\"/g' file"),
                arguments("$client.Credentials = '%s'", "$client.Credentials = New-Object NetworkCredential"),
                arguments("$config.password = '%s'", "$config.password = $env:APP_PASSWORD"),
                arguments("Cookie: lang=ru; JSESSIONID=%s", "Cookie: theme=dark; lang=ru"),
                arguments("Set-Cookie: SESSION=%s; Path=/", "Set-Cookie: SESSION=; Max-Age=0"),
                arguments("accessToken:%s", "accessToken: expired"),
                arguments("Bearer bearer12%s", "Bearer ${REF}"));
    }

    @ParameterizedTest
    @MethodSource("fragments")
    public void detectsAndRedactsTheSameFragment(String pattern, String control) {
        String sample = pattern.formatted(DEMO);
        assertThat(matches(sample)).as(pattern).isNotEmpty();
        assertThat(PrivateText.mask(sample)).doesNotContain(DEMO);
        assertThat(matches(control)).as(control).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"password: required", "token=invalid", "password: invalid", "token=%s",
            "db.password=ENC(mock123)", "password=[redacted]", "token_hash=unitX!41f",
            "password=${EXT}", "password={{ .Values.password }}", "password=secretRef",
            "password=${ENV:?required}", "cookie: session=deleted", "token=token",
            "passWord=***", "password: {0}", "PASSWORD_REGEX=[0-9]+", "password=hash(value)",
            "password = :password", "password = ?", "password: mandatory", "accessToken: unknown",
            "sessionId: traceId", "proxyUsername: demo", "password: must be changed"})
    public void excludesMetadataTemplatesAndPhrases(String sample) {
        assertThat(matches(sample)).isEmpty();
    }

    public static List<InlineCredentials.Match> matches(String text) {
        List<InlineCredentials.Match> found = new ArrayList<>();
        InlineCredentials.scan(text, found::add);
        return found;
    }

    @Test
    public void commentsAreReportedAsWeakerEvidenceAtTheCorrectLine() {
        ProjectFixture app = new ProjectFixture(folder)
                .source("Batch.java", "class Batch {\n // password=" + DEMO + "\n}")
                .write("application.yml", "name: ok\n# пароль: " + DEMO + "\n")
                .write("application.properties", "name=ok\n! password: " + DEMO + "\n")
                .write("seed.sql", "SELECT 1;\n-- secret=" + DEMO + "\n");
        assertThat(app.check(embedded)).hasSize(4).allSatisfy(violation -> {
            assertThat(violation.line()).isEqualTo(2);
            assertThat(violation.confidence()).isEqualTo(Confidence.SUSPICION);
            assertThat(violation.message()).doesNotContain(DEMO);
        });
    }

    @Test
    public void identifiesSecretAndContactInsideStaticLogEvents() {
        String source = """
                class A {
                    public void run(org.slf4j.Logger log) {
                        log.info("password=unitX!41f");
                        log.info("password={}", "***");
                        log.info("phone=+1 (202) 555-0142");
                        log.info("cvv=123");
                        log.info("phone=****");
                        log.info("{\\"accessToken\\":\\"unitX!41f\\"}");
                    }
                }
                """;
        assertThat(RuleTests.lines(new SensitiveDataLoggingRule(), source)).containsExactly(3, 6, 8);
        assertThat(RuleTests.lines(new PersonalDataLoggingRule(), source)).containsExactly(5);
    }

    @Test
    public void followsDialectAndPhysicalLineOfTheLiteral() {
        ProjectFixture app = new ProjectFixture(folder).write("V1__seed.sql", """
                CREATE ROLE demo LOGIN PASSWORD
                   'unitZ!92e';
                ALTER USER test IDENTIFIED BY "unitZ!92e";
                CREATE USER demo WITH PASSWORD = 'unitZ!92e';
                INSERT INTO logins(name, password)
                VALUES ('A', null),
                -- no credentials here
                       ('B','unitZ!92e'),
                       ('C','${REF}');
                SELECT 'password=unitZ!92e';
                """);
        assertThat(app.check(new ResourceCredentialRule())).extracting(Violation::line).containsExactly(2, 3, 4, 8);
        assertThat(app.check(embedded)).extracting(Violation::line).containsExactly(10);
    }
}

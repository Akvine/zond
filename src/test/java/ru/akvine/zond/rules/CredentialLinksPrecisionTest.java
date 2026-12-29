package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.HardcodedCredentialsRule;
import ru.akvine.zond.rules.security.SecretInConfigRule;
import ru.akvine.zond.rules.support.privacy.RedactionDictionary;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class CredentialLinksPrecisionTest {
    private static final String DEMO = "qaOnly!39T";
    private static final String SETTINGS = "pool.entry=" + DEMO;
    private static final String CLIENT = """
            class Client {
                public void init(org.springframework.core.env.Environment env) {
                    %s;
                }
                public void forward(String value) { ds.setPassword(value); }
                public void ignore(String value) { ds.setStatus(value); }
            }
            """;

    @TempDir
    public Path folder;

    private final SecretInConfigRule rule = new SecretInConfigRule();

    @ParameterizedTest
    @ValueSource(strings = {
            "String password = env.getProperty(\"pool.entry\")",
            "String apiKey = env.getRequiredProperty(\"pool.entry\")",
            "ds.setPassword(env.getProperty(\"pool.entry\"))",
            "String x = env.getProperty(\"pool.entry\"); ds.setPassword(x)",
            "String x = env.getProperty(\"pool.entry\"); String tmp = x; ds.setPassword(tmp)",
            "String x = env.getProperty(\"pool.entry\"); forward(x)",
            "String x = env.getProperty(\"pool.entry\"); this.password = x",
            "map.put(\"password\", env.getProperty(\"pool.entry\"))",
            "java.util.Map.of(\"id\", \"value\", \"password\", env.getProperty(\"pool.entry\"))",
            "String x = env.getProperty(\"pool.entry\"); ds.setPassword(true ? x : source())",
            "ds.setPassword(env.getProperty(\"pool.entry\").trim())"})
    public void locatesPlainSettingFromItsJavaConsumer(String body) {
        ScanContext context = client(CLIENT.formatted(body));
        assertLinked(context);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "String title = env.getProperty(\"pool.entry\")",
            "String x = env.getProperty(\"pool.entry\"); ds.setStatus(x)",
            "String x = env.getProperty(\"pool.entry\"); ignore(x)",
            "String x = env.getProperty(\"pool.entry\"); x = other(); ds.setPassword(x)",
            "String x = env.getProperty(\"pool.entry\"); ds.setPassword(false ? x : source())",
            "String x = env.getProperty(\"pool.entry\"); ds.setPassword(x.length())",
            "if (false) { ds.setPassword(env.getProperty(\"pool.entry\")); }",
            "String password = System.getProperty(\"pool.entry\")",
            "String password = new java.util.Properties().getProperty(\"pool.entry\")",
            "String password = env.getProperty(\"pool.other\")",
            "java.util.Map.of(\"id\", env.getProperty(\"pool.entry\"), \"password\", source())",
            "ds.setPassword(env.getProperty(\"pool.entry\").replaceAll(\".\", \"*\"))"})
    public void unrelatedOrInfeasibleJavaUsesStaySilent(String body) {
        assertThat(rule.checkContext(client(CLIENT.formatted(body)))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "@Value(\"${pool.entry}\") String password;",
            "@Value(\"${EXTERNAL:${pool.entry}}\") String password;",
            "@Value(\"${pool.entry}\") String x; public void bind() { ds.setPassword(x); }",
            "@Value(\"${pool.entry}\") String x; public void bind() { String password = x; }",
            "@ConfigProperty(name=\"pool.entry\") String password;",
            "public void init(@Value(\"${pool.entry}\") String password) {}",
            "public void init(@Value(\"${pool.entry}\") String x) { ds.setPassword(x); }",
            "public String getPassword() { return env.getProperty(\"pool.entry\"); } org.springframework.core.env.Environment env;",
            "public void init(org.eclipse.microprofile.config.Config cfg) { String password = cfg.getValue(\"pool.entry\", String.class); }"})
    public void supportsInjectedFieldsParametersAndGetters(String member) {
        assertLinked(client("class App { " + member + " }"));
    }

    @Test
    public void relaxedBindingIsConfinedToConfigurationProperties() {
        ScanContext context = new ProjectFixture(folder)
                .source("Config.java", """
                        @ConfigurationProperties("pool") record Config(String entryText) {
                            public void init() { ds.setPassword(entryText); }
                        }
                        """)
                .write("application.properties", "pool.entry-text=" + DEMO).context();
        assertLinked(context);
    }

    @Test
    public void aliasesRespectFallbackPrecedenceAndPathPolicy() {
        MockEnvironment env = new MockEnvironment().withProperty("pool.entry", DEMO)
                .withProperty("pool.inner", "${pool.entry}")
                .withProperty("pool.external", "${LIVE:${pool.inner}}");
        assertThat(env.resolveRequiredPlaceholders("${pool.external}")).isEqualTo(DEMO);
        ScanContext context = new ProjectFixture(folder)
                .write("application.properties", SETTINGS + "\n" + """
                        pool.inner=${pool.entry}
                        pool.external=${LIVE:${pool.inner}}
                        spring.datasource.password=${pool.external}
                        """).context();
        assertLinked(context);
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(rule.checkContext(context)).singleElement().satisfies(finding -> {
            assertThat(finding.steps()).extracting(Violation.Step::line).containsExactly(1, 2, 3, 4);
            assertThat(finding.reportMessage()).contains("запасное").doesNotContain(DEMO);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"${ONLY_RUNTIME}", "ENC(demo)", "vault:internal/ref", "<dummy>", "",
            "${pool.entry}", "${A:${pool.entry}}", "${A:${B:}}", "${external}"})
    public void cyclesAndReferencesAreNotPlainValues(String value) {
        ScanContext context = new ProjectFixture(folder)
                .write("application.properties", "pool.entry=" + value + "\nservice.password=${pool.entry}").context();
        assertThat(rule.checkContext(context)).isEmpty();
    }

    @Test
    public void inactiveSourcesUnrelatedModulesAndUnreachableDefaultsAreIsolated() {
        ScanContext context = new ProjectFixture(folder)
                .write("application.properties", SETTINGS + "\nprimary=${EXTERNAL}\nservice.password=${primary:${pool.entry}}")
                .write("application-dev.properties", "service.password=${pool.entry}").context();
        assertThat(rule.checkContext(context)).isEmpty();
        ScanContext other = client("class App { @Value(\"${pool.entry}\") String password; }");
        assertLinked(other);
        assertThat(rule.checkContext(other.forModule(List.of(), other.configFiles(), List.of()))).isEmpty();
    }

    @Test
    public void mergesMultipleConsumersOfOneSettingAndRetainsOtherDefinitions() {
        ScanContext context = new ProjectFixture(folder)
                .write("application.yml", """
                        pool:
                          entry: qaOnly!39T
                          external: ${LIVE:qaOnly!39T}
                        store:
                          password: ${pool.entry}
                          api-key: ${pool.entry}
                          token: ${pool.external}
                        """).context();
        assertThat(rule.checkContext(context)).extracting(Violation::line).containsExactlyInAnyOrder(2, 3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"@Value(\"${SOURCE:qaOnly!39T}\") String password;",
            "@Value(\"${SITE:${INPUT:qaOnly!39T}}\") String apiKey;",
            "@Value(\"${SITE:${DB_PASSWORD:qaOnly!39T}}\") String x;",
            "@ConfigProperty(name=\"entry\",defaultValue=\"qaOnly!39T\") String password;",
            "public void setup(@Value(\"${site:qaOnly!39T}\") String password) {}"})
    public void neutralDefaultsInSecretInjectionPoints(String body) {
        assertThat(RuleTests.check(new HardcodedCredentialsRule(), "class Config { " + body + " }"))
                .singleElement().satisfies(item -> assertThat(item.message()).doesNotContain(DEMO));
    }

    @ParameterizedTest
    @ValueSource(strings = {"@other.Value(\"${SOURCE:qaOnly!39T}\") String password;",
            "@other.Value(\"qaOnly!39T\") String password;",
            "@other.ConfigProperty(name=\"password\", defaultValue=\"qaOnly!39T\") String x;",
            "@Value(\"${SITE:${APP_NAME:qaOnly!39T}}\") String x;", "@Value(\"${LABEL:}\") String password;"})
    public void ignoresUnrelatedAnnotationsAndEmptyValues(String body) {
        assertThat(RuleTests.check(new HardcodedCredentialsRule(), "class Config { " + body + " }")).isEmpty();
    }

    public ScanContext client(String program) {
        return new ProjectFixture(folder).source("Client.java", program)
                .write("application.properties", SETTINGS).context();
    }

    public void assertLinked(ScanContext context) {
        List<Violation> findings = rule.checkContext(context);
        assertThat(findings).singleElement().satisfies(item -> {
            assertThat(item.file().getFileName().toString()).endsWith(".properties");
            assertThat(item.line()).isEqualTo(1);
            assertThat(item.steps()).isEmpty();
            assertThat(item.reportMessage()).doesNotContain(DEMO);
        });
        assertThat(RedactionDictionary.of(context).mask("outside " + DEMO)).doesNotContain(DEMO);
    }
}

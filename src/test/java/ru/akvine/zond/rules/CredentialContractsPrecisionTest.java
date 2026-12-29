package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.HardcodedCredentialsRule;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

public class CredentialContractsPrecisionTest {
    private static final String DEMO = "unitX!47j";
    private static final String CALL = """
            class Client {
                public void run(String supplied, boolean flag, javax.sql.DataSource db, java.security.KeyStore store,
                                java.io.InputStream stream, org.springframework.http.HttpHeaders headers) throws Exception {
                    %s;
                }
            }
            """;
    private final HardcodedCredentialsRule rule = new HardcodedCredentialsRule();

    @ParameterizedTest
    @ValueSource(strings = {
            "db.getConnection(supplied, INPUT)",
            "headers.setBasicAuth(INPUT)",
            "new org.springframework.http.client.support.BasicAuthenticationInterceptor(supplied,INPUT)",
            "new feign.auth.BasicAuthRequestInterceptor(supplied, INPUT)",
            "new jakarta.mail.PasswordAuthentication(supplied, INPUT)",
            "new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(supplied, INPUT, null)",
            "software.amazon.awssdk.auth.credentials.AwsBasicCredentials.create(supplied,INPUT)",
            "software.amazon.awssdk.auth.credentials.AwsSessionCredentials.create(supplied,supplied,INPUT)",
            "new com.amazonaws.auth.BasicSessionCredentials(supplied,INPUT,supplied)",
            "new com.azure.storage.common.StorageSharedKeyCredential(supplied,INPUT)",
            "okhttp3.Credentials.basic(supplied, INPUT)",
            "new java.net.PasswordAuthentication(supplied, INPUT.toCharArray())",
            "store.load(stream,INPUT.toCharArray())",
            "store.getKey(supplied,INPUT.toCharArray())",
            "new java.security.KeyStore.PasswordProtection(INPUT.toCharArray())",
            "headers.set(org.springframework.http.HttpHeaders.AUTHORIZATION, \"Bearer \" + INPUT)"
    })
    public void knownLibraryPositions(String statement) {
        String example = CALL.formatted(statement);
        assertThat(RuleTests.check(rule, example.replace("INPUT", "\"" + DEMO + "\"")))
                .singleElement().satisfies(report -> {
                    assertThat(report.confidence()).isEqualTo(Confidence.CONFIRMED);
                    assertThat(report.reportMessage()).doesNotContain(DEMO);
                });
        assertThat(RuleTests.check(rule, example.replace("INPUT", "supplied"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "db.getConnection(\"unitX!47j\",supplied)",
            "okhttp3.Credentials.basic(\"unitX!47j\", supplied)",
            "store.getKey(\"unitX!47j\",supplied.toCharArray())",
            "software.amazon.awssdk.auth.credentials.AwsSessionCredentials.create(\"unitX!47j\",supplied,supplied)",
            "java.util.Map.of(\"client-id\",\"unitX!47j\", \"password\", supplied)",
            "java.util.Map.of(\"token-ttl\",\"unitX!47j\")",
            "headers.set(\"WWW-Authenticate\", \"Basic\")",
            "headers.set(\"Authorization\", \"Bearer \" + supplied)",
            "if (false) { headers.setBearerAuth(\"unitX!47j\"); }"
    })
    public void keepsLoginAndMetadataOutOfFindings(String source) {
        assertThat(RuleTests.check(rule, CALL.formatted(source))).isEmpty();
    }

    @Test
    public void recognizesDomainConstructorsAndOverloadedMethods() {
        String source = """
                record Login(String user,String password) {}
                @lombok.AllArgsConstructor class Config {
                    private String name;
                    private String apiKey;
                }
                class Client {
                    public void configure(String user, String secret) { auth.apply(user, secret); }
                    public void configure(int code, String message) { target.use(message); }
                    public void credentials(String password,String name) { user.login(name,password); }
                    public void run(String provided) {
                        Login a=new Login(provided,"unitX!47j");
                        Login b=new Login("unitX!47j",provided);
                        Config c=new Config(provided,"unitX!47j");
                        configure(provided,"unitX!47j");
                        configure(2,"unitX!47j");
                        credentials("unitX!47j",provided);
                        credentials(provided,"unitX!47j");
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactlyInAnyOrder(11, 13, 14, 16);
    }

    @Test
    public void localClassesDoNotInheritLibraryContractsByName() {
        String source = """
                class PasswordAuthentication { public PasswordAuthentication(String a, String b) {} }
                class DataSource { public void getConnection(String a,String b) {} }
                class Client {
                    public void run(String external, DataSource db) {
                        db.getConnection(external,"unitX!47j");
                        new PasswordAuthentication(external,"unitX!47j");
                    }
                }
                """;
        assertThat(RuleTests.check(rule, source)).isEmpty();
    }

    @Test
    public void followsDelegationAcrossFilesKeepingOnlyTheRelevantArgument() {
        Map<String, String> files = Map.of(
                "Auth.java", """
                        class Auth {
                            public void configure(String name, String data) { use(data); }
                            public void use(String v) { headers.setBearerAuth(v); }
                        }
                        """,
                "Route.java", """
                        class Route {
                            public void call(Auth client,String input) {
                                client.configure(input,"unitX!47j");
                                client.configure("unitX!47j",input);
                            }
                        }
                        """);
        assertThat(RuleTests.checkProject(rule, files)).extracting(Violation::line).containsExactly(3);
    }

    @Test
    public void preservesAFlagAcrossNegationEarlyExitAndConditionalSelection() {
        String source = """
                class Client {
                    public void configure(String v, boolean use) { headers.setBearerAuth(use ? v : read()); }
                    public void bridge(String v, boolean disabled) { configure(v, !disabled); }
                    public void outer(String v, boolean enabled) { if (!enabled) { return; } bridge(v, false); }
                    public void init() {
                        bridge("unitX!47j",true);
                        bridge("unitX!47j",false);
                        outer("unitX!47j",false);
                        outer("unitX!47j",true);
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactlyInAnyOrder(7, 9);
    }

    @Test
    public void evaluatesOnlyReachableConsumerPaths() {
        String source = """
                class Client {
                    public void configure(String v, boolean use) { if (use) { headers.setBearerAuth(v); } }
                    public void outer(String v, boolean enabled) { configure(v, enabled); }
                    public void init() {
                        configure("unitX!47j",false);
                        configure("unitX!47j",true);
                        outer("unitX!47j",false);
                        outer("unitX!47j",true);
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactlyInAnyOrder(6, 8);
    }

    public static Stream<Arguments> constructed() {
        return Stream.of(
                arguments("java.util.Map.of(\"name\", supplied, \"secret\", INPUT)", "supplied"),
                arguments("java.util.Map.ofEntries(java.util.Map.entry(\"client_secret\", INPUT))", "supplied"),
                arguments("java.util.Collections.singletonMap(\"token\", INPUT)", "supplied"),
                arguments("settings.header(org.springframework.http.HttpHeaders.AUTHORIZATION,\"Bearer \"+INPUT)", "supplied"),
                arguments("String target = String.valueOf(INPUT); conf.setPassword(target)", "supplied"),
                arguments("String x=java.util.Objects.requireNonNullElse(supplied, INPUT); conf.setPassword(x)", "supplied"),
                arguments("String password=new String(INPUT)", "supplied"),
                arguments("String token=String.join(\"\", INPUT,\"z\")", "supplied"),
                arguments("String password=\"unit%s\".formatted(INPUT)", "supplied"),
                arguments("String password=String.format(\"%2$s%1$s\", \"abc\", INPUT)", "supplied"),
                arguments("String password=INPUT.trim()", "supplied"),
                arguments("String token=Optional.ofNullable(source()).orElseGet(()->INPUT)", "supplied"),
                arguments("String password=StringUtils.defaultIfBlank(get(), INPUT)", "other()"));
    }

    @ParameterizedTest
    @MethodSource("constructed")
    public void constantFragmentsVersusDynamicInput(String example, String supplied) {
        String method = CALL.formatted(example);
        assertThat(RuleTests.check(rule, method.replace("INPUT", "\"" + DEMO + "\""))).hasSize(1);
        assertThat(RuleTests.check(rule, method.replace("INPUT", supplied))).isEmpty();
    }

    @Test
    public void detectsLiteralInjectionReturnAndCharArrays() {
        String source = """
                class Auth {
                    @Value("unitX!47j") String password;
                    public String getPassword() { return "unitX!47j"; }
                    public String getToken() { return "token"; }
                    public String clientSecret() { return "unitX!47j"; }
                    public char[] privateKey() { return new char[] {'u','n','i','t','7','Y','!'}; }
                    public String getAccount() { return "unitX!47j"; }
                }
                """;
        List<Violation> findings = RuleTests.check(rule, source);
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(2, 3, 5, 6);
        assertThat(findings).allSatisfy(issue -> assertThat(issue.message()).doesNotContain(DEMO));
    }
}

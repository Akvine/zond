package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ChangingRetryKeyRule;
import ru.akvine.zond.rules.logical.RetryNonIdempotentOperationRule;
import ru.akvine.zond.rules.logical.RetryableWithoutRecoverRule;
import ru.akvine.zond.rules.performance.RetryMultiplicationRule;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.retry.RetryPolicy;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class RetryPolicyPrecisionTest {
    private static final String RETRY = "org.springframework.retry.annotation";
    private static final String FRAMEWORK = "org.springframework.resilience.annotation";

    private final RetryNonIdempotentOperationRule unprotected = new RetryNonIdempotentOperationRule();
    private final ChangingRetryKeyRule changing = new ChangingRetryKeyRule();

    private static String client(String family, String annotation, String action) {
        return """
                import java.util.*;
                import java.util.concurrent.TimeUnit;
                import org.springframework.web.client.*;
                import org.springframework.http.*;
                import %s.*;
                @Service
                class Gateway {
                    private final RestTemplate template = new RestTemplate();
                    private static final int LIMIT = 2;
                    private static final String ID = "Idempotency-Key";

                    %s
                    public String debit(String order, String requestId) {
                        %s
                    }
                }
                """.formatted(family, annotation, action);
    }

    private static String post(String header) {
        return client(RETRY, "@Retryable", """
                HttpHeaders headers = new HttpHeaders();
                %s
                HttpEntity<String> data = new HttpEntity<>(order, headers);
                return template.postForObject("/payment", data, String.class);
                """.formatted(header));
    }

    public static RetryPolicy policy(String code) {
        SourceFile source = RuleTests.parse(Path.of("Gateway.java"), code);
        return RetryPolicy.of(source.nodesOf(MethodDeclaration.class).getFirst());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "legacy | @Retryable | 3 | 2000",
            "legacy | @Retryable(maxAttempts=LIMIT) | 2 | 1000",
            "legacy | @Retryable(maxAttempts=1, maxAttemptsExpression=\"4\", backoff=@Backoff(delay=120)) | 4 | 360",
            "legacy | @Retryable(maxAttemptsExpression=\"#{1}\") | 1 | 0",
            "framework | @Retryable | 4 | 3000",
            "framework | @Retryable(maxRetries=0) | 1 | 0",
            "framework | @Retryable(maxRetries=LIMIT, delay=1, timeUnit=TimeUnit.SECONDS) | 3 | 2000",
            "framework | @Retryable(maxRetries=7, maxRetriesString=\"0\") | 1 | 0",
            "framework | @Retryable(maxRetries=3, delayString=\"PT2S\") | 4 | 6000"
    })
    public void countsTheInitialCallAccordingToTheFramework(String family, String metadata, int attempts, long wait) {
        String code = client(family.equals("legacy") ? RETRY : FRAMEWORK, metadata, "return order;");
        RetryPolicy policy = policy(code);
        assertThat(policy.attempts()).isEqualTo(attempts);
        assertThat(policy.totalWaitMillis()).isEqualTo(wait);
    }

    @Test
    public void resolvesPropertiesOnTheDeclaringModuleAndHonorsStringOverrides() {
        String example = client(FRAMEWORK, "@Retryable(maxRetries=3, maxRetriesString=\"${payments.retries}\")",
                "return template.postForObject(\"/payment\", order, String.class);");
        assertThat(policy(example).attempts()).isNegative();
        List<SourceFile> files = RuleTests.project(Map.of("Gateway.java", example));
        ConfigFile config = new ConfigFile(Path.of("application.properties"), List.of(
                new ConfigProperty("payments.retries", "0", 1)));
        ScanContext context = new ScanContext(Path.of("."), files, List.of(config), List.of());
        SpringConditions.install(List.of(context));
        assertThat(RetryPolicy.of(files.getFirst().nodesOf(MethodDeclaration.class).getFirst()).attempts()).isEqualTo(1);
        assertThat(unprotected.checkContext(context)).isEmpty();
    }

    @Test
    public void distinguishesClassPolicyMethodOverrideAndUnrelatedImports() {
        String example = client(RETRY, "@Retryable(maxAttempts=1)",
                "return template.postForObject(\"/payment\", order, String.class);")
                .replace("@Service", "@Service @Retryable(maxAttempts=5)");
        assertThat(RuleTests.lines(unprotected, example)).isEmpty();
        String inherited = example.replace("@Retryable(maxAttempts=1)", "");
        assertThat(RuleTests.lines(unprotected, inherited)).hasSize(1);
        assertThat(RuleTests.lines(unprotected, inherited.replace(RETRY + ".*", "billing.Retryable"))).isEmpty();
        assertThat(RuleTests.lines(unprotected, inherited.replace("@Service", "@Service @Idempotent"))).isEmpty();
        assertThat(RuleTests.lines(unprotected, inherited.replace("org.springframework.web.client.*", "billing.RestTemplate"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "String doc = \"Idempotency-Key\";", "headers.set(\"X-Debug\", requestId);",
            "headers.add(ID, requestId); headers.clear();", "headers.set(ID, requestId); headers.remove(ID);",
            "HttpHeaders extra = new HttpHeaders(); extra.set(ID, requestId);",
            "if (false) { headers.set(ID, requestId); }", "headers.set(ID, \"\");"})
    public void aMarkerHasToReachTheHttpEntity(String initialization) {
        String code = post(initialization);
        assertThat(RuleTests.check(unprotected, code)).extracting(Violation::confidence).containsExactly(Confidence.SUSPICION);
        assertThat(RuleTests.lines(changing, code)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"headers.set(ID, requestId);", "headers.add(\"idempotency-key\", order);",
            "HttpHeaders other = headers; other.set(ID, requestId);",
            "headers.set(ID, UUID.randomUUID().toString()); headers.set(ID, requestId);"})
    public void stableRequestKeysSurviveAttempts(String initialization) {
        String code = post(initialization);
        assertThat(RuleTests.lines(unprotected, code)).isEmpty();
        assertThat(RuleTests.lines(changing, code)).isEmpty();
    }

    @Test
    public void tracksRegenerationAcrossLocalVariablesAndThroughExchange() {
        String code = post("String retry = \"p-\" + UUID.randomUUID(); headers.set(ID, retry);")
                .replace("template.postForObject(\"/payment\", data, String.class)",
                        "template.exchange(\"/payment\", HttpMethod.POST, data, String.class).getBody()");
        assertThat(RuleTests.lines(changing, code)).hasSize(1);
        assertThat(RuleTests.lines(changing, code.replace("HttpMethod.POST", "HttpMethod.GET"))).isEmpty();
        assertThat(RuleTests.lines(changing, code.replace("@Retryable", "@Retryable(maxAttempts=1)"))).isEmpty();
        assertThat(RuleTests.lines(unprotected, code)).isEmpty();
    }

    @Test
    public void findsNestedRetriesThroughHelpersAndHonorsSelfInvocation() {
        RetryMultiplicationRule rule = new RetryMultiplicationRule();
        String code = """
                import org.springframework.resilience.annotation.Retryable;
                class Entry {
                    private Gateway provider;
                    @Retryable public void process() { helper(); }
                    private void helper() { provider.fetch(); }
                }
                class Gateway { @Retryable(maxRetries=2) public void fetch() {} }
                """;
        assertThat(RuleTests.check(rule, code)).singleElement().satisfies(v -> assertThat(v.message()).contains("4 × 3 = 12"));
        assertThat(RuleTests.lines(rule, code.replace("provider.fetch()", "new Gateway().fetch()"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("maxRetries=2", "maxRetries=0"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("helper();", "this.helper();").replace("private void helper()",
                "@Retryable public void helper()").replace("provider.fetch()", ""))).isEmpty();
    }

    @Test
    public void doesNotAskTheNativeSpringFrameworkForALegacyRecoverMethod() {
        RetryableWithoutRecoverRule recovery = new RetryableWithoutRecoverRule();
        String framework = client(FRAMEWORK, "@Retryable", "return order;");
        assertThat(RuleTests.lines(recovery, framework)).isEmpty();
        assertThat(RuleTests.lines(recovery, client(RETRY, "@Retryable(maxAttempts=1)", "return order;"))).isEmpty();
        assertThat(RuleTests.lines(recovery, client(RETRY, "@Retryable", "return order;"))).hasSize(1);
    }

    private static String fluent(String body) {
        return client(RETRY, "@Retryable(maxAttempts=3)", body)
                .replace("RestTemplate template = new RestTemplate()", "RestClient client = RestClient.create()");
    }

    @Test
    public void checksTheExecutedRequestAndDistinguishesAHandledFailureFromRethrowing() {
        String request = "client.post().uri(\"/order\").body(order).retrieve()";
        assertThat(RuleTests.lines(unprotected, fluent(request + "; return order;"))).isEmpty();
        String execute = "return " + request + ".body(String.class);";
        assertThat(RuleTests.lines(unprotected, fluent(execute))).hasSize(1);
        String guarded = "try {" + execute + "} catch (RestClientException failure) {return \"failed\";}";
        assertThat(RuleTests.lines(unprotected, fluent(guarded))).isEmpty();
        assertThat(RuleTests.lines(unprotected, fluent(guarded.replace("return \"failed\";", "throw failure;")))).hasSize(1);
    }

    @Test
    public void tracksStoredBuildersAndHeadersCopiedFromLocalMaps() {
        String code = fluent("""
                RestClient.RequestBodySpec post = client.post().uri("/orders");
                post.header(ID, requestId);
                return post.body(order).retrieve().body(String.class);
                """);
        assertThat(RuleTests.lines(unprotected, code)).isEmpty();
        assertThat(RuleTests.lines(changing, code)).isEmpty();
        assertThat(RuleTests.lines(changing, code.replace("ID, requestId", "ID, UUID.randomUUID().toString()"))).hasSize(1);
        String copy = fluent("""
                HttpHeaders headers = new HttpHeaders();
                headers.add(ID, UUID.randomUUID().toString());
                return client.post().uri("/orders").headers(out -> out.addAll(headers))
                        .body(order).retrieve().body(String.class);
                """);
        assertThat(RuleTests.lines(changing, copy)).hasSize(1);
        assertThat(RuleTests.lines(unprotected, copy)).isEmpty();
        String stable = copy.replace("UUID.randomUUID().toString()", "requestId");
        assertThat(RuleTests.lines(changing, stable)).isEmpty();
        assertThat(RuleTests.lines(unprotected, stable)).isEmpty();
    }

    @Test
    public void followsAHelperGeneratingTheKeyInsideTheAttempt() {
        String code = fluent("""
                return client.post().uri("/orders").header(ID, key(order)).body(order).retrieve().body(String.class);
                """);
        code = code.substring(0, code.lastIndexOf('}')) + """
                    private String key(String value) {
                        return UUID.randomUUID().toString();
                    }
                }
                """;
        assertThat(RuleTests.lines(changing, code)).hasSize(1);
        assertThat(RuleTests.lines(changing, code.replace("UUID.randomUUID().toString()", "value"))).isEmpty();
        assertThat(RuleTests.lines(unprotected, code)).isEmpty();
    }
}

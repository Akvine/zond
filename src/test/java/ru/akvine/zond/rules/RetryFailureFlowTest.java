package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.RetryNonIdempotentOperationRule;
import ru.akvine.zond.rules.logical.RetryableWithoutRecoverRule;
import ru.akvine.zond.rules.performance.RetryMultiplicationRule;

import static org.assertj.core.api.Assertions.assertThat;

public class RetryFailureFlowTest {
    private static final String RETRY = """
            import org.springframework.retry.annotation.*;
            import java.io.*;
            import java.util.*;
            class Loader {
                @Retryable(retryFor=IOException.class, recover="fallback")
                public List<String> read(String key, int index) throws IOException { return null; }
                @Recover List<String> fallback(IOException problem, String key, int index){return null;}
            }
            """;
    private static final String NESTED = """
            import org.springframework.retry.annotation.*;
            import java.io.*;
            class Reader {
                private Gateway gateway;
                @Retryable(maxAttempts=4, retryFor=IOException.class)
                public String fetch() throws Exception {
                    return helper();
                }
                private String helper() throws Exception {
                    %s
                }
            }
            class Gateway {
                @Retryable(maxAttempts=3, retryFor=IOException.class)
                public String read() throws IOException { throw new FileNotFoundException(); }
                %s
            }
            """;
    private final RetryableWithoutRecoverRule recovery = new RetryableWithoutRecoverRule();
    private final RetryMultiplicationRule nested = new RetryMultiplicationRule();

    @ParameterizedTest
    @ValueSource(strings = {
            "List<Integer> fallback(IOException problem, String key, int index)",
            "List<String> fallback(SQLException problem, String key, int index)",
            "List<String> fallback(IOException problem, int key, int index)",
            "List<String> another(IOException problem, String key, int index)",
            "List<String> fallback(IOException problem, String key, long index)",
            "String fallback(IOException problem, String key, int index)"
    })
    public void recoverMustBeApplicable(String signature) {
        String code = RETRY.replace("List<String> fallback(IOException problem, String key, int index)", signature);
        assertThat(RuleTests.lines(recovery, code)).hasSize(1);
    }

    @Test
    public void exceptionHierarchyBoxingAndMultipleRecoveryMethods() {
        assertThat(RuleTests.lines(recovery, RETRY)).isEmpty();
        assertThat(RuleTests.lines(recovery, RETRY.replace("IOException problem, String key, int index",
                "Exception problem, CharSequence key, Integer index"))).isEmpty();
        String both = RETRY.replace("retryFor=IOException.class", "retryFor={IOException.class,IllegalStateException.class}");
        assertThat(RuleTests.lines(recovery, both)).hasSize(1);
        assertThat(RuleTests.lines(recovery, both.replace("class Loader {",
                "class Loader { @Recover List<String> fallback(RuntimeException e,String key,int index){return null;}"))).isEmpty();
        assertThat(RuleTests.lines(recovery, both.replace("recover=", "notRecoverable=IllegalStateException.class, recover="))).isEmpty();
        assertThat(RuleTests.lines(recovery, RETRY.replace("@Recover", "@audit.Recover"))).hasSize(1);
    }

    @Test
    public void inheritedHandlerAndDisabledRetries() {
        String code = RETRY.replace("class Loader {","class Loader extends Base {")
                .replace("@Recover", "} class Base { @Recover");
        assertThat(RuleTests.lines(recovery, code)).isEmpty();
        String disabled = RETRY.replace("retryFor=IOException.class", "noRetryFor=Throwable.class")
                .replace("@Recover", "");
        assertThat(RuleTests.lines(recovery, disabled)).isEmpty();
    }

    @Test
    public void onlyFailuresThatEscapeTheInnerPolicyMultiplyAttempts() {
        String direct = "return gateway.read();";
        String code = NESTED.formatted(direct, "");
        assertThat(RuleTests.check(nested, code)).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("4 × 3 = 12"));
        assertThat(RuleTests.lines(nested, code.replace("maxAttempts=4, retryFor=IOException",
                "maxAttempts=4, retryFor=SQLException"))).isEmpty();
        assertThat(RuleTests.lines(nested, code.replace("maxAttempts=3, retryFor=IOException",
                "maxAttempts=3, retryFor=IllegalArgumentException"))).isEmpty();
        assertThat(RuleTests.lines(nested, NESTED.formatted(direct,
                "@Recover String handle(IOException failure){return \"cache\";}"))).isEmpty();
        assertThat(RuleTests.lines(nested, NESTED.formatted(direct,
                "@Recover String handle(IOException failure){throw new RuntimeException(failure);}"))).hasSize(1);
    }

    @Test
    public void followsCatchFinallyAndTranslatedExceptionsThroughAHelper() {
        String guarded = "try{return gateway.read();}catch(FileNotFoundException | EOFException failure){%s}";
        assertThat(RuleTests.lines(nested, NESTED.formatted(guarded.formatted("return null;"), ""))).isEmpty();
        assertThat(RuleTests.lines(nested, NESTED.formatted(guarded.formatted("throw failure;"), ""))).hasSize(1);
        assertThat(RuleTests.lines(nested, NESTED.formatted(guarded.formatted("throw new IllegalArgumentException();"), ""))).isEmpty();
        assertThat(RuleTests.lines(nested, NESTED.formatted("try{return gateway.read();}finally{return null;}", ""))).isEmpty();
        assertThat(RuleTests.lines(nested, NESTED.formatted("return gateway.read();","")
                .replace("return helper();", "try{return helper();}catch(IOException e){return null;}"))).isEmpty();
    }

    @Test
    public void transportFailureAndLaterIndependentFailureAreDifferentPaths() {
        RetryNonIdempotentOperationRule rule = new RetryNonIdempotentOperationRule();
        String code = """
                class Api {
                    RestTemplate client;
                    @Retryable(noRetryFor=RestClientException.class)
                    public void run(){client.postForObject("/items", entity, String.class);}
                }
                """;
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("String.class);", "String.class); saveReceipt();"))).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("noRetryFor=RestClientException", "retryFor=IOException"))).hasSize(1);
    }
}

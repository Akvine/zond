package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;
import ru.akvine.zond.rules.codesmell.SleepInTestRule;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

public class ReturnedNetworkCallTest {
    private static final String HANDLER = """
            import java.util.*;
            import java.util.function.*;
            import org.springframework.web.client.RestTemplate;
            class Fetcher {
                private final RestTemplate client = new RestTemplate();
                public Function<String, String> reader() {
                    return id -> client.getForObject(id, String.class);
                }
                public Supplier<String> request(String key) {
                    return () -> load(key);
                }
                private String load(String key) {
                    return client.getForObject(key, String.class);
                }
                public void run(List<String> keys) {
                    %s
                }
            }
            """;

    private final HttpCallInLoopRule rule = new HttpCallInLoopRule(21);

    @ParameterizedTest
    @ValueSource(strings = {
            "for (String key : keys) { queue.add(request(key)); }",
            "for (String key : keys) { reader(); }",
            "keys.stream().map(this::request).toList();",
            "Function<String, String> read = reader(); read.apply(\"one\");",
            "keys.stream().map(reader()).count();",
            "keys.stream().limit(1).map(reader()).toList();",
            "keys.stream().map(reader());",
            "Function<String, String> read = reader(); read = other(); keys.forEach(read::apply);"
    })
    public void returningOrStoringAHandlerDoesNotRunItsBody(String body) {
        assertThat(RuleTests.lines(rule, HANDLER.formatted(body))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "for (String key : keys) { request(key).get(); }",
            "for (String key : keys) { reader().apply(key); }",
            "Function<String, String> read = reader(); for (String key : keys) { read.apply(key); }",
            "Supplier<String> fetch = request(\"fixed\"); for (String key : keys) { fetch.get(); }",
            "keys.stream().map(reader()).toList();",
            "Function<String, String> read = reader(); keys.stream().map(read).toList();",
            "Function<String, String> read = reader(); keys.forEach(read::apply);"
    })
    public void aRepeatedInvocationIsReportedAtTheConsumer(String body) {
        assertThat(RuleTests.lines(rule, HANDLER.formatted(body))).containsExactly(16);
    }

    @Test
    public void constructionMayPerformAnIndependentRequest() {
        String code = HANDLER.formatted("for (String key : keys) { queue.add(request(key)); }")
                .replace("return () -> load(key);", "load(key); return () -> key;");
        assertThat(RuleTests.lines(rule, code)).containsExactly(16);
    }

    @ParameterizedTest
    @ValueSource(strings = {"RuleFunction", "RequestInterceptor", "Pipeline"})
    public void reductionCombinesHandlersWithoutCallingThem(String handler) {
        String source = """
                import java.util.List;
                import org.springframework.web.client.RestTemplate;
                interface RuleFunction {
                    RestTemplate client = new RestTemplate();
                    String apply(String key);
                    default RuleFunction combine(RuleFunction next) {
                        return key -> next.apply(client.getForObject(key, String.class));
                    }
                    static RuleFunction compose(List<RuleFunction> items) {
                        return items.stream().reduce(RuleFunction::combine).orElseThrow();
                    }
                }
                """.replace("RuleFunction", handler);
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        String immediate = source.replace("return key ->", "client.getForObject(\"check\", String.class); return key ->");
        assertThat(RuleTests.lines(rule, immediate)).containsExactly(10);
    }

    @Test
    public void aWebFilterChainUsesItsContinuationForOneRequest() {
        String source = """
                package org.springframework.web.reactive.function.client;
                import org.springframework.web.client.RestTemplate;
                interface ExchangeFilterFunction {
                    RestTemplate client = new RestTemplate();
                    Object filter(Object request, ExchangeFunction chain);
                    default ExchangeFilterFunction combine(ExchangeFilterFunction other) {
                        return (request, chain) -> filter(request, next -> client.getForObject(next, String.class));
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        String loop = source.replace("next -> client.getForObject(next, String.class)",
                "next -> ids.stream().map(id -> client.getForObject(id, String.class)).toList()");
        assertThat(RuleTests.lines(rule, loop)).hasSize(1);
    }

    @Test
    public void compositionAndInvocationHaveDifferentOperationCounts() {
        AtomicInteger calls = new AtomicInteger();
        Function<Integer, Integer> increment = input -> {
            calls.incrementAndGet();
            return input + 1;
        };
        Function<Integer, Integer> chain = List.of(increment, increment, increment).stream()
                .reduce(Function::andThen).orElseThrow();
        assertThat(calls.get()).isZero();
        assertThat(chain.apply(0)).isEqualTo(3);
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    public void delayedResponseMayRunOnAnotherThread() {
        String source = """
                class Pending {
                    @Test public void delayed() {
                        submit(() -> Thread.sleep(100));
                    }
                }
                """;
        assertThat(RuleTests.check(new SleepInTestRule(), source)).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("лямбда").doesNotContain("поток теста"));
    }
}

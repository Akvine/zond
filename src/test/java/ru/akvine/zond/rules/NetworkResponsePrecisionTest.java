package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class NetworkResponsePrecisionTest {
    private static final String SEND = "httpClient.sendAsync(build(id), HttpResponse.BodyHandlers.ofString())";
    private static final String MONO = "webClient.get().uri(id).retrieve().bodyToMono(String.class)";

    public List<Integer> lines(String body) {
        return RuleTests.lines(new HttpCallInLoopRule(), """
                class Remote {
                    private RestTemplate rest;
                    private WebClient webClient;
                    private RestClient restClient;
                    private HttpClient httpClient;
                    private OkHttpClient okHttpClient;
                    private SearchClient searchClient;
                    private ActionListener<Response> sink;
                    private Callback callback;
                    private String listener;
                    public void fetch(List<String> ids) throws Exception {
                        for (String id : ids) {
                            %s
                        }
                    }
                }
                """.formatted(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {".join()", ".get()", ".get(1, TimeUnit.SECONDS)", ".thenApply(x -> x.body()).join()",
            ".orTimeout(1, TimeUnit.SECONDS).join()", ".toCompletableFuture().get()"})
    public void aWaitInTheSameIterationMakesAsynchronousRequestsSequential(String terminal) {
        assertThat(lines(SEND + terminal + ";")).containsExactly(13);
        assertThat(lines("CompletableFuture<HttpResponse<String>> pending = " + SEND + "; pending" + terminal + ";"))
                .containsExactly(13);
        assertThat(lines(MONO + ".toFuture()" + terminal + ";")).containsExactly(13);
    }

    @ParameterizedTest
    @ValueSource(strings = {"rest.getForObject(\"/listener/\" + id, String.class);",
            "rest.getForObject(listener, String.class, id);",
            "recordAsync(rest.getForEntity(id, String.class));",
            "send(rest.getForObject(id, String.class),sink);",
            "accept(rest.getForEntity(id,String.class), responseListener);",
            "okHttpClient.newCall(request).execute();",
            "webClient.get().uri(id).retrieve().bodyToMono(String.class).block();",
            "Mono<String> value = webClient.get().uri(id).retrieve().bodyToMono(String.class); value.blockOptional();",
            "restClient.get().uri(id).retrieve().body(String.class);"})
    public void payloadStringsAndOuterMethodNamesCannotHideABlockingCall(String statement) {
        assertThat(lines(statement)).containsExactly(13);
    }

    @ParameterizedTest
    @ValueSource(strings = {"searchClient.execute(request, sink);", "searchClient.execute(request, callback);",
            "searchClient.execute(request, new ActionListener());", "searchClient.execute(request, ActionListener.wrap(a,b));",
            "searchClient.execute(request, (ActionListener) callback);", "okHttpClient.newCall(request).enqueue(callback);",
            "webClient.get().uri(id);", "webClient.get().uri(id).retrieve();",
            "webClient.get().uri(id).retrieve().bodyToMono(String.class).subscribe();",
            "httpClient.connectTimeout();", "httpClient.version();", "httpClient.executor().isPresent();",
            "okHttpClient.newCall(request);", "restClient.get().uri(id).retrieve();",
            "searchClient.admin().indices().delete(request, ActionListener.wrap(a, b));"})
    public void callbacksAndBuildersDoNotWaitForAnHttpResponse(String statement) {
        assertThat(lines(statement)).isEmpty();
    }

    @Test
    public void waitMustReferToTheSameValueInTheSameLoop() {
        String start = "CompletableFuture<HttpResponse<String>> pending = " + SEND + "; ";
        assertThat(lines(start + "CompletableFuture<HttpResponse<String>> alias = pending; alias.join();"))
                .containsExactly(13);
        assertThat(lines(start + "pending = completed(); pending.join();")).isEmpty();
        assertThat(lines(start + "other.join(); pending.isDone();")).isEmpty();
        assertThat(lines(start + "pending.getNow(null);")).isEmpty();
    }

    public List<Integer> jetty(String request) {
        return RuleTests.lines(new HttpCallInLoopRule(), """
                import java.util.List;
                import org.eclipse.jetty.client.HttpClient;
                import org.eclipse.jetty.client.Request;
                class Send {
                    public void run(List<String> ids, HttpClient httpClient, Request request) throws Exception {
                        for (String id : ids) {
                            %s
                        }
                    }
                }
                """.formatted(request));
    }

    @ParameterizedTest
    @ValueSource(strings = {"httpClient.start();", "httpClient.newRequest(id);", "httpClient.POST(id).path(id);",
            "httpClient.newRequest(id).method(\"POST\").send(listener);", "request.send(listener);"})
    public void jettySetupAndAsyncRequestsDoNotWaitForPayloads(String request) {
        assertThat(jetty(request)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"httpClient.GET(id);", "httpClient.newRequest(id).method(\"GET\").send();",
            "httpClient.POST(id).path(id).send();", "Request created = httpClient.newRequest(id); created.send();",
            "request.send();"})
    public void jettyBlockingRequestIsCountedAtSend(String request) {
        assertThat(jetty(request)).containsExactly(7);
    }

    @Test
    public void startCanBeAnApplicationEndpoint() {
        String code = """
                import org.springframework.web.service.annotation.GetExchange;
                import java.util.List;
                interface JobClient { @GetExchange("/start") public String start(String id); }
                class Jobs {
                    public void scan(List<String> ids, JobClient client) {
                        for (String id : ids) { client.start(id); }
                    }
                }
                """;
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), code)).containsExactly(6);
    }

    public List<Integer> netty(String request) {
        return RuleTests.lines(new HttpCallInLoopRule(), """
                import java.util.List;
                import reactor.netty.http.client.HttpClient;
                import reactor.core.publisher.Mono;
                import reactor.test.StepVerifier;
                class Send {
                    public void run(List<String> ids, HttpClient httpClient) {
                        for (String id : ids) {
                            %s
                        }
                    }
                }
                """.formatted(request));
    }

    @ParameterizedTest
    @ValueSource(strings = {"httpClient.runOn(loops);", "httpClient.responseTimeout(timeout);",
            "httpClient.request(method);", "httpClient.get().uri(id).response();",
            "httpClient.post().uri(id).send(content).responseSingle(handler).subscribe();",
            "Mono<?> response = httpClient.get().uri(id).response(); StepVerifier.create(response).expectComplete();",
            "Mono<?> response = httpClient.get().uri(id).response(); StepVerifier.create(other).verifyComplete();",
            "Mono<?> response = httpClient.get().uri(id).response(); response = cached(); StepVerifier.create(response).verifyComplete();",
            "Mono<?> response = httpClient.get().uri(id).response(); other.verifyComplete();",
            "Mono<?> response = httpClient.get().uri(id).response(); vendor.StepVerifier.create(response).verifyComplete();"})
    public void reactorNettyConfigurationAndPendingPublishersDoNotWaitForANetworkResponse(String request) {
        assertThat(netty(request)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"httpClient.get().uri(id).response().block();",
            "httpClient.request(method).uri(id).responseContent().aggregate().asString().block();",
            "httpClient.post().uri(id).send(content).responseSingle(handler).toFuture().join();",
            "Mono<?> response = httpClient.get().uri(id).response(); response.block();",
            "Mono<?> response = httpClient.get().uri(id).response(); StepVerifier.create(response).expectNextCount(1).verifyComplete();",
            "StepVerifier.create(httpClient.get().uri(id).response()).expectComplete().verify();",
            "Mono<?> response = httpClient.get().uri(id).response(); Mono<?> next = response.map(f); next.block();",
            "Mono<?> response = httpClient.get().uri(id).response(); StepVerifier.create(response.map(f)).expectComplete().verify(timeout);"})
    public void awaitingTheSameResponseWhetherDirectlyOrThroughAStepVerifierIsVisible(String request) {
        assertThat(netty(request)).containsExactly(8);
    }

    public List<Integer> testClient(String client, String factory, String statement) {
        return RuleTests.lines(new HttpCallInLoopRule(), """
                import java.util.List;
                import org.springframework.test.web.reactive.server.WebTestClient;
                import org.springframework.test.web.servlet.client.RestTestClient;
                class Sample {
                    public void run(List<String> ids) {
                        %s testClient = %s;
                        for (String id : ids) {
                            %s
                        }
                    }
                }
                """.formatted(client, factory, statement));
    }

    @ParameterizedTest
    @ValueSource(strings = {"WebTestClient.bindToController(handler).configureClient().build()",
            "WebTestClient.bindToApplicationContext(context).build()",
            "WebTestClient.bindToRouterFunction(route).build()", "WebTestClient.bindToWebHandler(handler).build()",
            "RestTestClient.bindToController(handler).build()", "RestTestClient.bindTo(mvc).build()"})
    public void aSpringClientBoundToInProcessHandlersDoesNotUseTheNetwork(String factory) {
        assertThat(testClient(factory.substring(0, factory.indexOf('.')), factory,
                "testClient.get().uri(id).exchange().expectStatus().isOk();")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"WebTestClient", "RestTestClient"})
    public void aSpringClientBoundToAServerExecutesAtExchange(String client) {
        String factory = client + ".bindToServer().baseUrl(address).build()";
        assertThat(testClient(client, factory, "testClient.get().uri(id);")).isEmpty();
        assertThat(testClient(client, factory, "testClient.get().uri(id).exchange().expectStatus().isOk();"))
                .containsExactly(8);
        assertThat(testClient(client, client + ".bindToApplicationContext(context).build()",
                "testClient = " + factory + "; testClient.get().uri(id).exchange();")).containsExactly(8);
    }

    @Test
    public void springTestTransportCanBeSetOnceInTheConstructor() {
        String code = """
                import java.util.List;
                import org.springframework.test.web.servlet.client.RestTestClient;
                class Sample {
                    private final RestTestClient client;
                    public Sample() { this.client = RestTestClient.%s.build(); }
                    public void run(List<String> ids) {
                        for (String id : ids) { this.client.get().uri(id).exchange().expectStatus().isOk(); }
                    }
                }
                """;
        HttpCallInLoopRule rule = new HttpCallInLoopRule();
        assertThat(RuleTests.lines(rule, code.formatted("bindTo(mvc)"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.formatted("bindToServer(factory)"))).containsExactly(7);
    }

    @Test
    public void applicationContextSpecOnlyBindsTheSpringType() {
        String source = """
                package org.springframework.test.web.reactive.server;
                import java.util.List;
                class Sample {
                    public void run(List<String> ids, Object context) {
                        ApplicationContextSpec spec = new ApplicationContextSpec(context);
                        WebTestClient testClient = spec.configureClient().build();
                        for (String id : ids) { testClient.get().uri(id).exchange(); }
                    }
                }
                """;
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), source)).isEmpty();
    }
}

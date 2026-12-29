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
}

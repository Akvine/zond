package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.RetryMultiplicationRule;
import ru.akvine.zond.rules.performance.UnboundedReactiveRetryRule;
import ru.akvine.zond.rules.streams.MultipleColdPublisherSubscriptionsRule;
import ru.akvine.zond.rules.streams.RecoveredBeforeRetryRule;
import ru.akvine.zond.rules.streams.ReplayedReactiveFailureRule;

import static org.assertj.core.api.Assertions.assertThat;

public class ReactorRetryPrecisionTest {
    private static final String HEADER = """
            import java.time.Duration;
            import java.util.concurrent.*;
            import java.util.function.Supplier;
            import reactor.core.publisher.*;
            import reactor.util.retry.Retry;
            class Fetcher {
                private static final long TWO = 2L;
                public int read() { return 2; }
                public CompletableFuture<Integer> fetch() {
                    return CompletableFuture.failedFuture(new IllegalStateException());
                }
                public void run() {
            """;
    private final Rule replay = new ReplayedReactiveFailureRule();
    private final Rule repeated = new MultipleColdPublisherSubscriptionsRule();
    private final Rule masked = new RecoveredBeforeRetryRule();
    private final Rule burst = new UnboundedReactiveRetryRule();
    private final Rule nested = new RetryMultiplicationRule();

    private void check(Rule rule, String body, boolean expected) {
        String code = HEADER + body + "\n    }\n}";
        assertThat(RuleTests.lines(rule, code)).as("%s in %s", rule.code(), body).hasSize(expected ? 1 : 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {".retry(2)", ".retry(TWO)", ".retryWhen(Retry.max(2))", ".retryWhen(Retry.fixedDelay(1, Duration.ofSeconds(2)))"})
    public void differentLifetimesOfSourcesAreNotInterchangeable(String policy) {
        String mono = "Mono.fromCallable(this::read)";
        String flux = "Flux.defer(() -> Flux.just(read()))";
        String cached = "Mono<Integer> reply = " + mono + ".cache();\n";
        String before = cached + "reply.hide()" + policy + ".block();";
        check(replay, before, true);
        check(repeated, before, false);
        check(replay, mono + policy + ".cache().block();", false);
        check(repeated, mono + policy + ".cache().block();", true);
        check(replay, mono + ".share()" + policy + ".block();", true);
        check(replay, flux + ".share()" + policy + ".blockLast();", false);
        check(repeated, flux + ".share()" + policy + ".blockLast();", true);
        check(replay, flux + ".cache(0)" + policy + ".blockLast();", true);
        check(replay, mono + ".cache(Duration.ZERO)" + policy + ".block();", false);
        check(repeated, mono + ".cache(Duration.ofSeconds(0))" + policy + ".block();", true);
        check(replay, mono + ".cache(Duration.ofSeconds(1))" + policy + ".block();", false);
        check(replay, "Mono.defer(() -> " + mono + ".cache())" + policy + ".block();", false);
        check(replay, cached + "reply = " + mono + "; reply" + policy + ".block();", false);
        check(repeated, cached + "reply = " + mono + "; reply" + policy + ".block();", true);
        check(replay, cached + "if (read() > 0) { reply = " + mono + "; } reply" + policy + ".block();", false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"fromFuture", "fromCompletionStage"})
    public void supplierMustCreateANewTask(String source) {
        String before = "CompletableFuture<Integer> task = fetch();\nMono." + source;
        String suffix = ".retry(1).block();";
        for (String value : new String[] {"task", "() -> task", "fetch()"}) {
            String sample = before + "(" + value + ")" + suffix;
            check(replay, sample, true);
            check(repeated, sample, false);
        }
        for (String value : new String[] {"this::fetch", "() -> fetch()"}) {
            String sample = "Mono." + source + "(" + value + ")" + suffix;
            check(replay, sample, false);
            check(repeated, sample, true);
        }
        String supplier = "Supplier<CompletableFuture<Integer>> values = this::fetch;\nMono." + source + "(values)" + suffix;
        check(repeated, supplier, true);
        check(replay, supplier, false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"onErrorReturn(-1)", "onErrorComplete()", "onErrorResume(e -> Mono.just(1))",
            "onErrorResume(e -> { return Mono.empty(); })"})
    public void fallbackConsumesFailureBeforeRetry(String fallback) {
        String source = "Mono.fromCallable(this::read).";
        String before = source + fallback + ".hide().retry(2).block();";
        String after = source + "retry(2)." + fallback + ".block();";
        check(masked, before, true);
        check(repeated, before, false);
        check(masked, after, false);
        check(repeated, after, true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"onErrorReturn(IllegalArgumentException.class, -1)", "onErrorComplete(e -> false)",
            "onErrorResume(e -> Mono.error(e))", "onErrorReturn(1).map(i -> { throw new IllegalStateException(); })"})
    public void partialRecoveryOrNewFailureLeavesRetryReachable(String fallback) {
        String body = "Mono.fromCallable(this::read)." + fallback + ".retry(2).block();";
        check(masked, body, false);
        check(repeated, body, true);
    }

    @Test
    public void requiresEffectiveSubscriptionAndChecksRetryPolicyAtTheUseSite() {
        String mono = "Mono.fromCallable(this::read)";
        check(nested, mono + ".retry(1).retryWhen(Retry.max(TWO)).block();", true);
        check(nested, mono + ".retry(0).retry(TWO).block();", false);
        check(repeated, mono + ".retry(1).retry(2).block();", true);
        check(replay, mono + ".cache().retry(1);", false);
        check(replay, mono + ".cache().retry(1).map(i -> i);", false);
        check(replay, "if (false) { " + mono + ".cache().retry(1).block(); }", false);
        check(replay, mono + ".cache().retryWhen(Retry.max(0)).block();", false);
        check(replay, mono + ".cache().retryWhen(Retry.indefinitely().maxAttempts(0)).block();", false);
        check(burst, mono + ".retry().block();", true);
        check(burst, mono + ".retry().timeout(Duration.ofSeconds(1)).block();", false);
        check(burst, mono + ".timeout(Duration.ofSeconds(1)).retry().block();", true);
        check(burst, "Retry mode = Retry.indefinitely(); " + mono + ".retryWhen(mode).block();", true);
        check(burst, mono + ".retryWhen(Retry.indefinitely().maxAttempts(2)).block();", false);
        check(burst, mono + ".retryWhen(Retry.indefinitely().filter(e -> false)).block();", false);
    }

    @Test
    public void onlyAppliesReactorContractsToReactor() {
        String source = """
                class Mono {
                    public Mono cache() { return this; }
                    public Mono retry(int attempts) { return this; }
                    public Mono retry() { return this; }
                    public Mono onErrorReturn(int fallback) { return this; }
                    public Mono run() { return cache().retry(2).onErrorReturn(1).retry(2).retry(); }
                }
                """;
        for (Rule rule : new Rule[] {replay, masked, burst, nested}) {
            assertThat(RuleTests.lines(rule, source)).isEmpty();
            String foreign = "import sample.Mono; class Job { public Mono run(Mono task) { "
                    + "return task.cache().retry(2).onErrorReturn(1).retry(2).retry(); } }";
            assertThat(RuleTests.lines(rule, foreign)).isEmpty();
        }
    }


    @Test
    public void followsCapturedTaskAcrossDeferAndThroughLocalFactory() {
        String before = "CompletableFuture<Integer> pending = fetch();\n";
        String eager = before + "Mono.defer(() -> Mono.fromFuture(pending)).retry(1).block();";
        String lazy = "Mono.defer(() -> Mono.fromFuture(fetch())).retry(1).block();";
        check(replay, eager, true);
        check(repeated, eager, false);
        check(replay, lazy, false);
        check(repeated, lazy, true);
        String declaring = "Mono<Integer> previous = Mono.fromCallable(this::read).cache();\n";
        check(replay, declaring + "Mono.defer(() -> previous).retry(1).block();", true);
        check(replay, declaring + "Mono.from(previous).retry(1).block();", true);
        String code = HEADER + """
                        Mono.fromFuture(prepare()).retry(2).block();
                        load().retry(2).block();
                    }
                    private Supplier<CompletableFuture<Integer>> prepare() { return this::fetch; }
                    private Mono<Integer> load() { return Mono.fromCallable(this::read).cache(); }
                }
                """;
        assertThat(RuleTests.lines(replay, code)).hasSize(1);
        assertThat(RuleTests.lines(repeated, code)).hasSize(1);
    }

    @Test
    public void separatesPerSubscriberTransformFromSharedCacheAndPerSignalExpiration() {
        String mono = "Mono.fromCallable(this::read)";
        String retry = ".retry(1).block();";
        check(replay, mono + ".transform(Mono::cache)" + retry, true);
        check(replay, mono + ".transformDeferred(Mono::cache)" + retry, false);
        check(repeated, mono + ".transform(Mono::cache)" + retry, false);
        check(repeated, mono + ".transformDeferred(Mono::cache)" + retry, true);
        check(replay, mono + ".cache().flatMap(Mono::just)" + retry, true);
        check(replay, mono + ".cache().switchIfEmpty(Mono.just(0))" + retry, true);
        check(repeated, mono + ".cache(v -> Duration.ofMinutes(2), e -> Duration.ZERO, () -> Duration.ZERO)" + retry, true);
    }

    @Test
    public void avoidsMultiplyingInactivePoliciesAndKeepsOneNoticePerColdSource() {
        String mono = "Mono.fromCallable(this::read)";
        String retry = ".retry(2).block();";
        check(nested, mono + ".onErrorComplete().retry(1)" + retry, false);
        check(nested, mono + ".cache().retry(1)" + retry, false);
        check(nested, mono + ".retry(1).cache()" + retry, false);
        check(repeated, "Mono<Integer> reply = " + mono + ".retry(1);\nreply.hide()" + retry, true);
        check(repeated, mono + ".onErrorComplete().retry(1)" + retry, false);
        check(masked, mono + ".onErrorReturn(Throwable.class, -1)" + retry, true);
        check(masked, mono + ".onErrorReturn(1).map(i -> i * 2)" + retry, true);
        check(masked, mono + ".onErrorResume(e -> Mono.just(read()))" + retry, false);
        check(masked, mono + ".onErrorResume(e -> { read(); return Mono.just(1); })" + retry, false);
        check(burst, "Mono.just(1).retry().block();", false);
    }
}

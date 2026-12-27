package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class ReactiveRetryContracts {
    private ReactiveRetryContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(905, """
                        import reactor.core.publisher.Mono;
                        import java.util.concurrent.CompletableFuture;
                        class CachedRate {
                            public Mono<Integer> refresh() {
                                return Mono.fromFuture(fetch()).retry(2);
                            }
                            private CompletableFuture<Integer> fetch() {
                                return CompletableFuture.failedFuture(new IllegalStateException());
                            }
                        }
                        """,
                        "fromFuture(fetch())", "fromFuture(this::fetch)"),
                change(906, """
                        import reactor.core.publisher.Mono;
                        import reactor.util.retry.Retry;
                        class CachedRate {
                            public Mono<Integer> refresh(Mono<Integer> load) {
                                return load.onErrorReturn(0).retryWhen(Retry.max(2));
                            }
                        }
                        """,
                        "onErrorReturn(0).retryWhen(Retry.max(2))", "retryWhen(Retry.max(2)).onErrorReturn(0)"),
                change(907, """
                        import reactor.core.publisher.Flux;
                        import reactor.util.retry.Retry;
                        class Reconnect {
                            public Flux<Long> connect(Flux<Long> readings) {
                                return readings.retryWhen(Retry.indefinitely());
                            }
                        }
                        """,
                        "Retry.indefinitely()", "Retry.backoff(3, java.time.Duration.ofMillis(250))"));
    }
}

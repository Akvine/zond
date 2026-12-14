package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.performance.BlockingCallInReactiveRule;
import ru.akvine.zond.rules.streams.MultipleColdPublisherSubscriptionsRule;

public class ReactiveExecutionPrecisionTest {
    private final Rule subscriptions = new MultipleColdPublisherSubscriptionsRule();
    private final Rule blocking = new BlockingCallInReactiveRule();

    @Test
    public void aliasesAndDerivedPublishersRetainTheIdentityOfTheColdSource() {
        String source = """
                class Service {
                    ReactiveCrudRepository repository;
                    public void save(Order order) {
                        Mono<Order> saved = repository.save(order);
                        Mono<Order> alias = saved;
                        alias.map(Order::id).block();
                        saved.publishOn(Schedulers.parallel()).subscribe();
                    }
                }
                """;
        assertThat(RuleTests.lines(subscriptions, source)).containsExactly(7);
        assertThat(RuleTests.lines(subscriptions, source.replace("repository.save(order)", "repository.save(order).cache()")))
                .isEmpty();
        assertThat(RuleTests.lines(subscriptions, source.replace("alias = saved", "alias = repository.save(order)")))
                .isEmpty();
        assertThat(RuleTests.lines(subscriptions, source.replace("alias.map", "alias.cache().map")
                .replace("saved.publishOn", "saved.cache().publishOn"))).containsExactly(7);
    }

    @Test
    public void exclusivePathsDoNotConstituteRepeatedSubscription() {
        String source = """
                class Service {
                    public void run(boolean immediate) {
                        Mono<String> load = Mono.fromCallable(this::read);
                        if (immediate) { load.block(); }
                        if (!immediate) { load.subscribe(); }
                    }
                }
                """;
        assertThat(RuleTests.lines(subscriptions, source)).isEmpty();
        assertThat(RuleTests.lines(subscriptions, source.replace("!immediate", "immediate"))).containsExactly(5);
        assertThat(RuleTests.lines(subscriptions, source.replace("if (!immediate)", "else"))).isEmpty();
        assertThat(RuleTests.lines(subscriptions, source.replace("if (!immediate) ", "")
                .replace("load.block();", "load.block(); return;"))).isEmpty();
    }

    @Test
    public void retryAndRepeatAffectOnlyUpstreamWorkNotAlreadyCached() {
        String source = """
                class Service {
                    ReactiveCrudRepository repository;
                    public Mono<Order> save(Order order) {
                        return repository.save(order).retry(2);
                    }
                }
                """;
        assertThat(RuleTests.lines(subscriptions, source)).containsExactly(4);
        assertThat(RuleTests.lines(subscriptions, source.replace("retry(2)", "retry(0)"))).isEmpty();
        assertThat(RuleTests.lines(subscriptions, source.replace("retry(2)", "cache().retry(2)"))).isEmpty();
        assertThat(RuleTests.lines(subscriptions, source.replace("retry(2)", "retry(2).cache()"))).containsExactly(4);
        assertThat(RuleTests.lines(subscriptions, source.replace("retry(2)", "retryWhen(Retry.max(2))")))
                .containsExactly(4);
        assertThat(RuleTests.lines(subscriptions, source.replace("retry(2)", "retryWhen(Retry.max(0))"))).isEmpty();
        String repeat = source.replace("Mono<Order>", "Flux<Order>").replace("retry(2)", "repeat(2)");
        assertThat(RuleTests.lines(subscriptions, repeat)).containsExactly(4);
        assertThat(RuleTests.lines(subscriptions, repeat.replace("repeat(2)", "repeat(0)"))).isEmpty();
    }

    @Test
    public void noSubscriberAndPureSourcesDoNotRepeatExternalEffects() {
        String source = """
                class Service {
                    public void run() {
                        Mono.fromCallable(this::read).retry(2).subscribe();
                    }
                }
                """;
        assertThat(RuleTests.lines(subscriptions, source)).containsExactly(3);
        assertThat(RuleTests.lines(subscriptions, source.replace(".subscribe()", ""))).isEmpty();
        assertThat(RuleTests.lines(subscriptions, source.replace("fromCallable(this::read)", "just(1)"))).isEmpty();
    }

    @Test
    public void repeatedLoopSubscriptionNeedsAReusableUpstreamObject() {
        String source = """
                class Service {
                    public void run(int[] ids) {
                        Mono<String> load = Mono.fromCallable(this::read);
                        for (int id : ids) { load.block(); }
                    }
                }
                """;
        assertThat(RuleTests.lines(subscriptions, source)).containsExactly(4);
        assertThat(RuleTests.lines(subscriptions, source.replace("int id : ids", "int id : new int[]{5}"))).isEmpty();
        assertThat(RuleTests.lines(subscriptions, source.replace("load.block();", "load.block(); break;"))).isEmpty();
        assertThat(RuleTests.lines(subscriptions, source.replace("this::read);", "this::read).cache();"))).isEmpty();
    }

    @Test
    public void publishOnProtectsOnlyCallbacksDownstreamOfTheSchedulerChange() {
        String source = """
                import reactor.core.publisher.Mono;
                class Service {
                    RestTemplate client;
                    public Mono<String> run(Mono<String> input) {
                        return input.map(url -> client.getForObject(url, String.class))
                                .publishOn(Schedulers.boundedElastic())
                                .map(url -> client.getForObject(url, String.class));
                    }
                }
                """;
        assertThat(RuleTests.lines(blocking, source)).containsExactly(5);
        assertThat(RuleTests.lines(blocking, source.replace("boundedElastic", "parallel"))).containsExactlyInAnyOrder(5, 7);
        assertThat(RuleTests.lines(blocking, source.replace("publishOn", "subscribeOn"))).isEmpty();
    }

    @Test
    public void nearestSubscribeOnAndLatestPublishOnChooseTheCallbackScheduler() {
        String source = """
                import reactor.core.publisher.Mono;
                class Service {
                    RestTemplate client;
                    public Mono<String> run() {
                        return Mono.fromCallable(() -> client.getForObject("/", String.class))
                                .subscribeOn(Schedulers.parallel())
                                .subscribeOn(Schedulers.boundedElastic())
                                .publishOn(Schedulers.boundedElastic())
                                .publishOn(Schedulers.single())
                                .map(url -> client.getForObject(url, String.class));
                    }
                }
                """;
        assertThat(RuleTests.lines(blocking, source)).containsExactlyInAnyOrder(5, 10);
        assertThat(RuleTests.lines(blocking, source.replace("parallel()", "boundedElastic()")
                .replace("single()", "boundedElastic()"))).isEmpty();
    }

    @Test
    public void schedulerAliasesAndSharedSourcesNeedAllConsumersToOffload() {
        String source = """
                import reactor.core.publisher.Mono;
                class Service {
                    RestTemplate client;
                    public Mono<String> run() {
                        Scheduler io = Schedulers.boundedElastic();
                        Mono<String> load = Mono.fromCallable(() -> client.getForObject("/", String.class));
                        return load.subscribeOn(io);
                    }
                }
                """;
        assertThat(RuleTests.lines(blocking, source)).isEmpty();
        assertThat(RuleTests.lines(blocking, source.replace("boundedElastic()", "parallel()"))).containsExactly(6);
        assertThat(RuleTests.lines(blocking, source.replace("return load", "load.subscribe(); return load")))
                .containsExactly(6);
    }

    @Test
    public void unconsumedMappingsDoNotExecuteEvenOnTheDefaultScheduler() {
        String source = """
                import reactor.core.publisher.Mono;
                class Service {
                    RestTemplate client;
                    public void run(Mono<String> source) {
                        source.map(url -> client.getForObject(url, String.class));
                    }
                }
                """;
        assertThat(RuleTests.lines(blocking, source)).isEmpty();
        assertThat(RuleTests.lines(blocking, source.replace("class));", "class)).subscribe();")))
                .containsExactly(5);
    }

    @Test
    public void cachingTheInputDoesNotMemoizeAWrittenOrder() {
        String source = """
                class Service {
                    ReactiveCrudRepository repository;
                    public Mono<Order> save(Order order) {
                        return Mono.just(order).cache().flatMap(item -> repository.save(item)).retry(1);
                    }
                }
                """;
        assertThat(RuleTests.lines(subscriptions, source)).containsExactly(4);
        assertThat(RuleTests.lines(subscriptions, source.replace("item -> repository.save(item)", "repository::save")))
                .containsExactly(4);
        assertThat(RuleTests.lines(subscriptions, source.replace("retry(1)", "cache().retry(1)"))).isEmpty();
        assertThat(RuleTests.lines(subscriptions, source.replace("repository.save(item)", "Mono.just(item)"))).isEmpty();
    }
}

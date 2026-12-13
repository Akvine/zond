package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.performance.ReactiveUnboundedConcurrencyRule;
import ru.akvine.zond.rules.streams.IgnoredReactivePublisherRule;
import ru.akvine.zond.rules.streams.MultipleColdPublisherSubscriptionsRule;
import ru.akvine.zond.rules.streams.ReactiveErrorConvertedToSuccessRule;
import ru.akvine.zond.rules.streams.ReactiveMapInsteadOfFlatMapRule;
import ru.akvine.zond.rules.streams.ReactiveOperatorResultIgnoredRule;
import ru.akvine.zond.rules.streams.ReactiveTransactionDetachedRule;

import static ru.akvine.zond.rules.EnterpriseSamples.verify;

class EnterpriseReactiveRulesTest {
    @Test
    void ignoredReactivePublisher() {
        verify(new IgnoredReactivePublisherRule(), """
                class S { ReactiveCrudRepository<Order,Long> repo; Mono<Void> run(Order o){ repo.save(o); return Mono.empty(); } }
                """, """
                class S { ReactiveCrudRepository<Order,Long> repo; Mono<Void> run(Order o){ return repo.save(o).then(); } }
                """);
    }

    @Test
    void reactiveOperatorResultIgnored() {
        verify(new ReactiveOperatorResultIgnoredRule(), """
                class S { Mono<Integer> run(Mono<Integer> data){ data.map(i -> i+1); return data; } }
                """, """
                class S { Mono<Integer> run(Mono<Integer> data){ return data.map(i -> i+1); } }
                """);
    }

    @Test
    void reactiveMapInsteadOfFlatMap() {
        verify(new ReactiveMapInsteadOfFlatMapRule(), """
                class S { ReactiveCrudRepository repo; void run(Mono<Order> data){ data.map(o -> repo.save(o)).subscribe(); } }
                """, """
                class S { ReactiveCrudRepository repo; void run(Mono<Order> data){ data.flatMap(o -> repo.save(o)).subscribe(); } }
                """);
    }

    @Test
    void multipleColdPublisherSubscriptions() {
        verify(new MultipleColdPublisherSubscriptionsRule(), """
                class S { ReactiveCrudRepository repo; void run(){ var save=repo.save(o); save.subscribe(); save.subscribe(); } }
                """, """
                class S { ReactiveCrudRepository repo; void run(){ var save=repo.save(o).cache(); save.subscribe(); save.subscribe(); } }
                """);
    }

    @Test
    void reactiveTransactionDetached() {
        verify(new ReactiveTransactionDetachedRule(), """
                class S { ReactiveCrudRepository<Order,Long> repo; @Transactional public Mono<Void> run(Order o){ repo.save(o).subscribe(); return Mono.empty(); } }
                """, """
                class S { ReactiveCrudRepository<Order,Long> repo; @Transactional public Mono<Void> run(Order o){ return repo.save(o).then(); } }
                """);
    }

    @Test
    void reactiveUnboundedConcurrency() {
        verify(new ReactiveUnboundedConcurrencyRule(), """
                class S { void run(Flux<Order> orders){ orders.flatMap(o -> save(o),Integer.MAX_VALUE).subscribe(); } }
                """, """
                class S { void run(Flux<Order> orders){ orders.flatMap(o -> save(o),16).subscribe(); } }
                """);
    }

    @Test
    void reactiveErrorConvertedToSuccess() {
        verify(new ReactiveErrorConvertedToSuccessRule(), """
                class S { ReactiveCrudRepository<Order,Long> repo; Mono<Void> run(Order o){ return repo.save(o).onErrorResume(e -> Mono.empty()).then(); } }
                """, """
                class S { ReactiveCrudRepository<Order,Long> repo; Mono<Void> run(Order o){ return repo.save(o).onErrorResume(e -> Mono.error(e)).then(); } }
                """);
    }
}

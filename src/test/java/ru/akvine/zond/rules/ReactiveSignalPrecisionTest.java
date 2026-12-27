package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.exceptions.SubscribeWithoutErrorHandlerRule;
import ru.akvine.zond.rules.performance.BlockingCallInReactiveRule;

import static org.assertj.core.api.Assertions.assertThat;

public class ReactiveSignalPrecisionTest {
    private final Rule subscriptions = new SubscribeWithoutErrorHandlerRule();
    private final Rule blocking = new BlockingCallInReactiveRule();

    @Test
    public void observationTranslationAndConditionalRecoveryCanStillDeliverAnError() {
        String source = """
                import reactor.core.publisher.Mono;
                class Jobs {
                    public void run(Mono<Integer> input) {
                        input.doOnError(log::warn).subscribe();
                        input.onErrorMap(IllegalStateException::new).subscribe(this::accept);
                        input.onErrorContinue((e, item) -> log.warn("skip", e)).subscribe();
                        input.onErrorReturn(ArithmeticException.class, 1).subscribe();
                        input.onErrorReturn(1).map(this::convert).subscribe();
                        input.onErrorResume(ex -> Mono.error(ex)).subscribe();
                        input.onErrorReturn(1).subscribe();
                        input.onErrorResume(ex -> Mono.empty()).subscribe();
                        input.onErrorComplete().subscribe();
                        input.doOnError(log::warn).subscribe(this::accept, this::failed);
                        input.map(this::convert).onErrorReturn(1).subscribe();
                        input.onErrorMap(IllegalArgumentException::new).onErrorReturn(1).subscribe();
                    }
                }
                """;
        assertThat(RuleTests.lines(subscriptions, source)).containsExactly(4, 5, 6, 7, 8, 9);
    }

    @Test
    public void detectsQualifiedTypesAndTracesAliasesButKeepsDifferentLibrariesSeparate() {
        String source = """
                class Pipeline {
                    public void start(reactor.core.publisher.Flux<String> rows, Feed other) {
                        rows.subscribe();
                        rows.filter(this::usable).map(this::save).subscribe(this::done);
                        reactor.core.publisher.Mono.error(new IllegalArgumentException()).subscribe();
                        reactor.core.publisher.Flux<String> safe = rows.onErrorReturn("missing");
                        safe.subscribe();
                        rows.subscribe(new Recorder());
                        other.map(this::save).subscribe();
                        reactor.core.publisher.Mono.just(1).subscribe();
                        reactor.core.publisher.Mono.empty().subscribe();
                    }
                }
                """;
        assertThat(RuleTests.lines(subscriptions, source)).containsExactly(3, 4, 5);
        assertThat(RuleTests.lines(subscriptions, """
                import reactor.core.publisher.Flux;
                class Work {
                    public void run(java.util.Observable local, app.Mono<Integer> custom, Flux<String> real) {
                        local.subscribe(listener);
                        custom.subscribe();
                        real.subscribe();
                    }
                }
                """)).containsExactly(6);
    }

    @Test
    public void ignoresNonPublisherBlockAndRespectsSchedulersForQualifiedTypes() {
        String source = """
                class Pipeline {
                    public reactor.core.publisher.Mono<String> load(reactor.core.publisher.Mono<String> value,
                            Gate gate) {
                        gate.block();
                        String raw = value.block();
                        return reactor.core.publisher.Mono.just(raw);
                    }
                }
                """;
        assertThat(RuleTests.lines(blocking, source)).containsExactly(5);
        assertThat(RuleTests.lines(blocking, source.replace("reactor.core.publisher.", "business."))).isEmpty();
    }
}

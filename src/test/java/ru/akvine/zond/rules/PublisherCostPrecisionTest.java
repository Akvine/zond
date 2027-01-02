package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class PublisherCostPrecisionTest {
    private static final String PUBLISH = """
            import reactor.core.publisher.Flux;
            import reactor.core.publisher.Mono;
            import java.util.*;
            public class Fetch {
                RestTemplate rest;
                ItemRepository repository;
                public void load(Flux<Integer> ids, Integer[] array, int count) {
                    %s.concatMap(id -> {
                        repository.findById(id);
                        return Mono.just(rest.getForObject("/items/" + id, String.class));
                    })%s.blockLast();
                }
            }
            """;

    public List<Violation> scan(Rule rule, String source, String suffix) {
        return RuleTests.check(rule, PUBLISH.formatted(source, suffix));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Flux.range(50, 1)", "Flux.range(0, 0)", "Flux.just(7)",
            "Flux.range(70, 1).delayElements(duration)", "ids.take(1)",
            "Flux.range(15, count).take(1)", "Flux.fromIterable(List.of(15))",
            "Flux.just(1, 2, 3).filter(id -> id > 0).take(1).map(id -> id + 2)"})
    public void aSingleItemCannotProduceRepeatedCalls(String source) {
        for (Rule rule : new Rule[]{new RepositoryCallInLoopRule(), new HttpCallInLoopRule()}) {
            assertThat(scan(rule, source, "")).as(rule.code()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Flux.range(50, 2)", "Flux.just(array)", "Flux.fromArray(array)", "Flux.just(1, 2)",
            "Flux.range(0, count)", "ids.take(count)", "Flux.range(0, 1).repeat(1)",
            "Flux.just(1).flatMap(this::expand)", "Flux.fromIterable(List.of(1, 2))"})
    public void controlsMustRetainPotentiallyRepeatedCalls(String source) {
        for (Rule rule : new Rule[]{new RepositoryCallInLoopRule(), new HttpCallInLoopRule()}) {
            assertThat(scan(rule, source, "")).as(rule.code()).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {".repeat(1)", ".retry()", ".retryWhen(policy)", ".repeatWhen(next)"})
    public void downstreamResubscriptionCanExecuteTheSameOperationAgain(String suffix) {
        assertThat(scan(new HttpCallInLoopRule(), "Flux.range(1, 1)", suffix)).hasSize(1);
    }

    @Test
    public void treatsRangeCountAsLengthRatherThanAnEndIndex() {
        assertThat(scan(new HttpCallInLoopRule(), "Flux.range(50, 3).delayElements(delay)", ""))
                .singleElement().satisfies(issue -> assertThat(issue.message()).contains("до 3", "подписк"));
        String unrelated = PUBLISH.formatted("Flux.range(7, 1)", "").replace("reactor.core.publisher.Flux", "app.Flux");
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), unrelated)).hasSize(1);
    }
}

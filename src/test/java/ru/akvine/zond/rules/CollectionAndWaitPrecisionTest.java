package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.concurrency.WaitWithoutTimeoutRule;
import ru.akvine.zond.rules.logical.ListGetFirstWithoutCheckRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class CollectionAndWaitPrecisionTest {
    @Test
    public void aTimeoutBelongsToOneStageAtOnePointInTime() {
        assertThat(RuleTests.lines(new WaitWithoutTimeoutRule(), """
                class Reports {
                    public void await(CompletableFuture<String> other, boolean limit) throws Exception {
                        CompletableFuture<String> ready = load().completeOnTimeout("", 30, TimeUnit.SECONDS);
                        ready.get();
                        other.get();
                        CompletableFuture<String> second = load();
                        if (limit) {
                            second.orTimeout(1, TimeUnit.SECONDS);
                        }
                        second.join();
                        CompletableFuture<String> third = load();
                        third.orTimeout(1, TimeUnit.SECONDS);
                        third.join();
                        CompletableFuture<String> last = load().orTimeout(1, TimeUnit.SECONDS);
                        last = load();
                        last.get();
                    }
                }
                """)).containsExactly(5, 10, 16);
    }

    @Test
    public void checkingCompletionLaterOrWithTheWrongPolarityDoesNotBoundWaiting() {
        assertThat(RuleTests.lines(new WaitWithoutTimeoutRule(), """
                class Reports {
                    public void run(Future<?> work, Future<?> other) throws Exception {
                        if (!work.isDone()) {
                            work.get();
                        }
                        other.get();
                        log.info("{}", other.isDone());
                    }
                }
                """)).containsExactly(4, 6);
    }

    @Test
    public void aSuccessfulReadOrAnActiveIterationProvesPresenceUntilMutation() {
        assertThat(RuleTests.lines(new ListGetFirstWithoutCheckRule(), """
                class Reader {
                    public void read(List<String> terms, List<String> labels) {
                        show(terms.get(0));
                        show(terms.get(0));
                        terms.clear();
                        show(terms.get(0));
                        for (String term : terms) {
                            show(terms.get(0));
                            show(labels.get(0));
                        }
                    }
                    public void changed(List<String> terms) {
                        for (String term : terms) {
                            terms.clear();
                            show(terms.get(0));
                        }
                    }
                    public void optional(boolean skip, List<String> input) {
                        log(skip ? "empty" : input.get(0));
                        show(input.get(0));
                    }
                }
                """)).containsExactly(3, 6, 9, 15, 19, 20);
    }

    @Test
    public void sortingAndMappingPreserveInputSizeButFilterAndFallbackCanProduceNothing() {
        assertThat(RuleTests.lines(new ListGetFirstWithoutCheckRule(), """
                class Dates {
                    public void read(Report input) {
                        if (CollectionUtils.isEmpty(input.getValues())) {
                            throw new IllegalArgumentException();
                        }
                        List<Date> days = parse(input.getId(), input.getValues());
                        consume(days.get(0));
                        if (CollectionUtils.isEmpty(input.getValues())) {
                            throw new IllegalArgumentException();
                        }
                        List<Date> filtered = filter(input.getValues());
                        consume(filtered.get(0));
                        if (CollectionUtils.isEmpty(input.getValues())) {
                            throw new IllegalArgumentException();
                        }
                        List<Date> safe = fallback(input.getValues());
                        consume(safe.get(0));
                    }
                    private List<Date> parse(int id, List<String> text) {
                        try {
                            return text.stream().map(Date::parse).sorted().toList();
                        } catch (RuntimeException error) {
                            throw new Rejected(id, error);
                        }
                    }
                    private List<Date> filter(List<String> text) {
                        return text.stream().filter(Objects::nonNull).map(Date::parse).toList();
                    }
                    private List<Date> fallback(List<String> text) {
                        if (disabled) {
                            return List.of();
                        }
                        return text.stream().map(Date::parse).toList();
                    }
                }
                """)).containsExactly(12, 17);
    }

    @Test
    public void inheritedTestFixtureIsDifferentFromProductionCodeUsingTheSameRepository() {
        List<SourceFile> files = RuleTests.project(Map.of(
                "src/test/java/Base.java", "@SpringBootTest class Base {}",
                "src/test/java/Fixture.java", """
                        class Fixture extends Base {
                            public Item load() { return repo.findAll().get(0); }
                        }
                        """,
                "src/main/java/Sample.java", """
                        class Sample {
                            public Item load() { return repo.findAll().get(0); }
                        }
                        """));
        ListGetFirstWithoutCheckRule rule = new ListGetFirstWithoutCheckRule();
        assertThat(files.stream().flatMap(source -> rule.check(source).stream()))
                .singleElement().satisfies(item -> assertThat(item.file().getFileName().toString()).isEqualTo("Sample.java"));
    }

    @Test
    public void completedFutureMustReachTheWaitWithoutReplacement() {
        String source = """
                class Reports {
                    public void await(CompletionService<String> queue, Future<String> current, boolean flag) throws Exception {
                        current.get();
                        current = queue.take();
                        current.get();
                        current = submit();
                        current.get();
                        if (flag) { current = queue.take(); }
                        current.get();
                    }
                }
                """;
        assertThat(RuleTests.lines(new WaitWithoutTimeoutRule(), source)).containsExactly(3, 7, 9);
    }

    @Test
    public void expirationFromAnEarlierIterationDoesNotApplyToANewFuture() {
        String source = """
                class Reports {
                    public void await() {
                        CompletableFuture<String> work = load().orTimeout(1, TimeUnit.SECONDS);
                        for (int i = 0; i < 10; i++) {
                            work.join();
                            work = load();
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new WaitWithoutTimeoutRule(), source)).containsExactly(5);
        assertThat(RuleTests.lines(new WaitWithoutTimeoutRule(), source.replace("work.join();",
                "work.orTimeout(1, TimeUnit.SECONDS); work.join();"))).isEmpty();
    }
}

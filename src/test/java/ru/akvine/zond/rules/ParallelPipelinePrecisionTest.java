package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.ParallelStreamSideEffectRule;
import ru.akvine.zond.rules.concurrency.TransactionalWithAsyncRule;
import ru.akvine.zond.rules.logical.TransactionalSelfInvocationRule;
import ru.akvine.zond.rules.streams.ParallelStreamWithIoRule;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;

public class ParallelPipelinePrecisionTest {
    public record Case(String chain, Supplier<Stream<Integer>> stream) {
    }

    public static Stream<Case> modes() {
        List<Integer> values = List.of(1, 2, 3);
        return Stream.of(
                new Case("values.stream().parallel()", () -> values.stream().parallel()),
                new Case("values.parallelStream().sequential()", () -> values.parallelStream().sequential()),
                new Case("values.stream().sorted().parallel().unordered()",
                        () -> values.stream().sorted().parallel().unordered()),
                new Case("values.stream().parallel().sequential().parallel()",
                        () -> values.stream().parallel().sequential().parallel()),
                new Case("StreamSupport.stream(values.spliterator(), true)",
                        () -> StreamSupport.stream(values.spliterator(), true)),
                new Case("StreamSupport.stream(values.spliterator(), false)",
                        () -> StreamSupport.stream(values.spliterator(), false)));
    }

    @ParameterizedTest
    @MethodSource("modes")
    public void allFourRulesShareTheModeReportedByTheJdk(Case sample) {
        String source = """
                import java.util.*;
                import java.util.stream.*;
                @Service class Service {
                    OrderRepository orderRepository;
                    @Transactional public void run(List<Integer> values) {
                        List<Integer> results = new ArrayList<>();
                        %s.forEach(n -> { results.add(n); orderRepository.save(n); store(n); });
                    }
                    @Transactional public void store(Integer value) {}
                }
                """.formatted(sample.chain());
        try (Stream<Integer> stream = sample.stream().get()) {
            int warnings = stream.isParallel() ? 1 : 0;
            for (Rule rule : List.of(new ParallelStreamSideEffectRule(), new ParallelStreamWithIoRule(),
                    new TransactionalWithAsyncRule(), new TransactionalSelfInvocationRule())) {
                assertThat(RuleTests.check(rule, source)).as(rule.code()).hasSize(warnings);
            }
        }
    }

    @Test
    public void orderedTerminalSerializesOnlyItsOwnConsumer() throws Exception {
        List<Integer> result = new ArrayList<>();
        try (ForkJoinPool pool = new ForkJoinPool(4)) {
            pool.submit(() -> IntStream.range(0, 2048).parallel().forEachOrdered(result::add))
                    .get(10, TimeUnit.SECONDS);
        }
        assertThat(result).containsExactlyElementsOf(IntStream.range(0, 2048).boxed().toList());
        String source = """
                class Example {
                    void run(List<Integer> input) {
                        List<Integer> before = new ArrayList<>();
                        List<Integer> after = new ArrayList<>();
                        input.parallelStream().forEachOrdered(after::add);
                        input.parallelStream().peek(before::add).forEachOrdered(after::add);
                        input.parallelStream().limit(1).forEach(after::add);
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new ParallelStreamSideEffectRule(), source);
        assertThat(findings).singleElement().satisfies(item -> {
            assertThat(item.line()).isEqualTo(6);
            assertThat(item.message()).contains("before").doesNotContain("after");
        });
    }

    @Test
    public void aliasAndStandaloneSwitchAffectEarlierStages() {
        String source = """
                import java.util.stream.*;
                class Example {
                    void run(List<Integer> input) {
                        List<Integer> results = new ArrayList<>();
                        Stream<Integer> first = input.stream().peek(results::add);
                        first.parallel();
                        first.toList();
                        Stream<Integer> second = input.parallelStream().peek(results::add);
                        second.sequential();
                        second.toList();
                        input.stream().mapToInt(n -> { results.add(n); return n; }).parallel().sum();
                    }
                }
                """;
        assertThat(RuleTests.lines(new ParallelStreamSideEffectRule(), source)).containsExactly(6, 11);
    }

    @Test
    public void aQueryNeedsATerminalAndAReachableElement() {
        String source = """
                import java.util.stream.*;
                class Service {
                    OrderRepository orderRepository;
                    @Transactional public void run(List<Integer> ids) {
                        ids.parallelStream().map(orderRepository::save);
                        ids.parallelStream().peek(orderRepository::save).isParallel();
                        ids.parallelStream().limit(0).forEach(orderRepository::save);
                        Stream<Integer> lazy = ids.parallelStream().map(orderRepository::save);
                        Stream<Integer> filtered = ids.stream().map(orderRepository::save);
                        filtered.parallel().toList();
                    }
                }
                """;
        for (Rule rule : List.of(new TransactionalWithAsyncRule(), new ParallelStreamWithIoRule())) {
            assertThat(RuleTests.lines(rule, source)).as(rule.code()).containsExactly(10);
        }
    }

    @Test
    public void aWorkerCanEstablishItsOwnTransactionBeforeTheSelfCall() {
        String source = """
                class Orders {
                    TransactionTemplate tx;
                    @Transactional public void batch(List<Integer> ids) {
                        ids.parallelStream().forEach(this::store);
                        ids.parallelStream().forEach(id -> tx.executeWithoutResult(status -> store(id)));
                        ids.parallelStream().forEach(this::save);
                        ids.parallelStream().sequential().forEach(this::store);
                        ids.parallelStream().limit(0).forEach(id -> store(id));
                    }
                    private void save(Integer id) { store(id); }
                    @Transactional public void store(Integer id) {}
                }
                """;
        assertThat(RuleTests.lines(new TransactionalSelfInvocationRule(), source)).containsExactly(4, 10);
    }

    @Test
    public void programmaticTransactionAndSuspensionMatterAtConsumptionTime() {
        String source = """
                class Orders {
                    OrderRepository orders;
                    void run(List<Integer> ids, PlatformTransactionManager manager) {
                        TransactionTemplate tx = new TransactionTemplate(manager);
                        tx.executeWithoutResult(status -> ids.parallelStream().forEach(orders::save));
                        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
                        tx.executeWithoutResult(status -> ids.parallelStream().forEach(orders::save));
                    }
                }
                """;
        assertThat(RuleTests.lines(new TransactionalWithAsyncRule(), source)).containsExactly(5);
    }
}

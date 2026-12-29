package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.streams.PeekWithSideEffectRule;
import ru.akvine.zond.rules.streams.ToMapWithoutMergeRule;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class StreamValuesPrecisionTest {
    private final ToMapWithoutMergeRule rule = new ToMapWithoutMergeRule();

    @Test
    public void verifiesRoundingAndDeferredEvaluationOnTheJdk() {
        long bound = 1L << 53;
        assertThat(LongStream.rangeClosed(bound - 3, bound).asDoubleStream().boxed()
                .collect(Collectors.toMap(d -> d, d -> d))).hasSize(4);
        assertThatThrownBy(() -> LongStream.rangeClosed(bound, bound + 1).asDoubleStream().boxed()
                .collect(Collectors.toMap(d -> d, d -> d))).isInstanceOf(IllegalStateException.class);
        String[] source = {"first", "second"};
        Stream<String> view = Arrays.stream(source);
        List<String> snapshot = List.of(source);
        source[1] = source[0];
        assertThat(snapshot.stream().collect(Collectors.toMap(x -> x, x -> x))).hasSize(2);
        assertThatThrownBy(() -> view.collect(Collectors.toMap(x -> x, x -> x)))
                .isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"toMap", "toUnmodifiableMap", "toConcurrentMap"})
    public void evaluatesOnlyTheKeysThatReachTheCollector(String collector) {
        List<Violation> findings = RuleTests.check(rule, """
                import java.util.*;
                import java.util.function.*;
                import java.util.stream.*;
                class Keys {
                    public void build() {
                        Stream.of(1, 1L).collect(Collectors.COLLECT(Function.identity(), t -> t));
                        Stream.of(1, 1L).collect(Collectors.COLLECT(String::valueOf, t -> t));
                        Arrays.asList(1, 2, 1).stream().skip(1).collect(Collectors.COLLECT(t -> t, t -> t));
                        List.of(1, 2, 1).stream().limit(2).collect(Collectors.COLLECT(t -> t, t -> t));
                        Stream.concat(Stream.of(1, 2), Stream.of(3, 4)).collect(Collectors.COLLECT(t -> t, t -> t));
                        Stream.concat(Stream.of(1, 2), Stream.of(2, 4)).collect(Collectors.COLLECT(t -> t, t -> t));
                        IntStream.of(1, 2).boxed().collect(Collectors.COLLECT(t -> t, t -> t));
                        DoubleStream.of(0.0, -0.0).boxed().collect(Collectors.COLLECT(t -> t, t -> t));
                        LongStream.of(2, 2L).boxed().collect(Collectors.COLLECT(t -> t, t -> t));
                        Arrays.stream(new int[]{1, 2, 2}, 0, 2).boxed().collect(Collectors.COLLECT(t -> t, t -> t));
                        Arrays.stream(new int[]{1, 2, 2}, 1, 3).boxed().collect(Collectors.COLLECT(t -> t, t -> t));
                    }
                }
                """.replace("COLLECT", collector));
        assertThat(findings).extracting(Violation::line).containsExactly(7, 11, 14, 16);
        assertThat(findings).allMatch(finding -> finding.confidence() == Confidence.CONFIRMED);
    }

    @Test
    public void provesIntegralRangeUniquenessWithoutEnumeratingLargeRanges() {
        assertThat(RuleTests.lines(rule, """
                import java.util.*;
                import java.util.stream.*;
                class Keys {
                    public void build(int start, int end) {
                        IntStream.range(start, end).boxed().collect(Collectors.toMap(t -> t, t -> t));
                        IntStream.range(start, end).mapToObj(Integer::valueOf).collect(Collectors.toMap(t -> t, t -> t));
                        IntStream.range(start, end).asDoubleStream().boxed().collect(Collectors.toMap(t -> t, t -> t));
                        LongStream.rangeClosed(Long.MIN_VALUE, Long.MAX_VALUE).boxed().collect(Collectors.toMap(t -> t, t -> t));
                        LongStream.range(0, 9007199254740993L).asDoubleStream().boxed().collect(Collectors.toMap(t -> t, t -> t));
                        LongStream.rangeClosed(0, 9007199254740993L).asDoubleStream().boxed().collect(Collectors.toMap(t -> t, t -> t));
                        IntStream.range(0, 6).map(t -> t % 2).boxed().collect(Collectors.toMap(t -> t, t -> t));
                        IntStream.range(0, 6).boxed().collect(Collectors.toMap(t -> 1, t -> t));
                    }
                }
                """)).containsExactly(10, 11, 12);
    }

    @Test
    public void evaluatesArrayBackedViewsAtTheTerminalOperation() {
        List<Violation> results = RuleTests.check(rule, """
                import java.util.*;
                import java.util.stream.*;
                class Keys {
                    public void check() {
                        String[] source = {"a", "b"};
                        Stream<String> direct = Arrays.stream(source);
                        source[1] = "a";
                        direct.collect(Collectors.toMap(t -> t, t -> t));
                        String[] other = {"a", "b"};
                        List<String> snapshot = List.of(other);
                        other[1] = "a";
                        snapshot.stream().collect(Collectors.toMap(t -> t, t -> t));
                        String[] data = {"a", "a"};
                        List<String> view = Arrays.asList(data);
                        data[1] = "b";
                        view.stream().collect(Collectors.toMap(t -> t, t -> t));
                        String[] captured = {"a", "a"};
                        Stream<String> saved = Stream.of(captured);
                        captured[0] = "b";
                        saved.collect(Collectors.toMap(t -> t, t -> t));
                    }
                }
                """);
        assertThat(results).extracting(Violation::line).containsExactly(8);
        assertThat(results.getFirst().confidence()).isEqualTo(Confidence.CONFIRMED);
    }

    @Test
    public void accountsForReplacementsThroughAViewUntilTheTerminalRead() {
        assertThat(RuleTests.lines(rule, """
                import java.util.*;
                import java.util.stream.*;
                class Keys {
                    public void build() {
                        List<String> names = Arrays.asList("a", "b");
                        Stream<String> late = names.stream();
                        List<String> alias = names;
                        alias.set(1, "a");
                        late.collect(Collectors.toMap(t -> t, t -> t));
                        List<String> words = Arrays.asList("a", "b");
                        List<String> copy = List.copyOf(words);
                        words.set(1, "a");
                        copy.stream().collect(Collectors.toMap(t -> t, t -> t));
                        List<String> data = new ArrayList<>(Set.of("a", "b"));
                        Stream<String> pipeline = data.stream();
                        data.add("a");
                        pipeline.collect(Collectors.toMap(t -> t, t -> t));
                        List<String> edited = Arrays.asList("a", "a");
                        edited.set(0, "fixed");
                        edited.stream().collect(Collectors.toMap(t -> t, t -> t));
                    }
                }
                """)).containsExactly(9, 17);
    }

    @Test
    public void checksPrecisionWhenBoxingIntoAFloatingPointType() {
        assertThat(RuleTests.lines(rule, """
                import java.util.stream.*;
                class Keys {
                    public void build() {
                        LongStream.rangeClosed(9007199254740990L, 9007199254740992L)
                            .mapToObj(Double::valueOf).collect(Collectors.toMap(t -> t, t -> t));
                        LongStream.rangeClosed(9007199254740990L, 9007199254740993L)
                            .boxed().map(Double::valueOf).collect(Collectors.toMap(t -> t, t -> t));
                        IntStream.rangeClosed(16777213, 16777216)
                            .mapToObj(Float::valueOf).collect(Collectors.toMap(t -> t, t -> t));
                        IntStream.rangeClosed(16777213, 16777217)
                            .mapToObj(Float::valueOf).collect(Collectors.toMap(t -> t, t -> t));
                    }
                }
                """)).containsExactly(7, 11);
    }

    @Test
    public void separatesChangingTheSourceFromCreatingAnEqualKey() {
        String source = """
                import java.util.*;
                import java.util.stream.*;
                class Keys {
                    public void build() {
                        String[] original = {"a", "a"};
                        Arrays.stream(original).peek(next -> original[1] = "b").collect(Collectors.toMap(t -> t, t -> t));
                        String[] changed = {"a", "b"};
                        Arrays.stream(changed).peek(next -> changed[1] = next).collect(Collectors.toMap(t -> t, t -> t));
                        String[] parallel = {"a", "b"};
                        Arrays.stream(parallel).peek(next -> parallel[1] = "b").parallel().collect(Collectors.toMap(t -> t, t -> t));
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(rule, source);
        assertThat(findings).extracting(Violation::line).containsExactly(8, 10);
        assertThat(findings).noneMatch(finding -> finding.confidence() == Confidence.CONFIRMED);
        assertThat(RuleTests.lines(new PeekWithSideEffectRule(), source))
                .containsExactly(6, 8, 10);
    }
}

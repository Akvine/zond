package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.NarrowingCastRule;
import ru.akvine.zond.rules.streams.SortedFindFirstRule;
import ru.akvine.zond.rules.streams.ToMapWithoutMergeRule;

import static org.assertj.core.api.Assertions.assertThat;

public class StreamSizePrecisionTest {
    private static final String METHOD = """
            import java.util.*;
            import java.util.stream.*;
            class Index {
                public int build(List<String> labels, String[] chunks, boolean flag, long external) {
                    %s
                }
            }
            """;
    private final ToMapWithoutMergeRule collisions = new ToMapWithoutMergeRule();

    private String collect(String input, String key) {
        return METHOD.formatted("return " + input + ".collect(Collectors.toMap(" + key + ", s -> s)).size();");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Stream.of(\"x\")", "Stream.ofNullable(flag ? \"yes\" : null)", "labels.stream().limit(1)",
            "labels.stream().limit(4).skip(3)", "labels.stream().flatMap(v -> labels.stream()).limit(1)",
            "List.of(\"x\").parallelStream()", "Stream.<String>empty()",
            "Collections.singleton(\"x\").stream().filter(String::isEmpty).map(s -> s.trim())"
    })
    public void noCollisionsWhenOnlyOneElementReachesTheCollector(String input) {
        assertThat(RuleTests.lines(collisions, collect(input, "s -> 1"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Stream.of(\"x\", \"y\")", "Stream.of(chunks)", "labels.stream().limit(2)",
            "labels.stream().limit(1).flatMap(s -> labels.stream())",
            "Stream.of(\"x\").mapMulti((s,out) -> {out.accept(s); out.accept(s);})",
            "Collections.nCopies(2,\"x\").stream()", "Stream.of(\"x\").flatMap(s -> Stream.of(s, s))"
    })
    public void canProduceDuplicates(String input) {
        assertThat(RuleTests.lines(collisions, collect(input, "s -> 1"))).hasSize(1);
    }

    @Test
    public void checksBothDataAndKeyTransformation() {
        String unique = "Stream.of(\"a\",\"b\")";
        String same = "s -> String.valueOf(s)";
        assertThat(RuleTests.lines(collisions, collect(unique, same))).isEmpty();
        assertThat(RuleTests.lines(collisions, collect(unique, "s -> s.length()"))).hasSize(1);
        assertThat(RuleTests.lines(collisions, collect("Stream.of(\"a\",\"a\")", same))).hasSize(1);
        assertThat(RuleTests.lines(collisions, collect("Stream.of(null,\"null\")", same))).hasSize(1);
        assertThat(RuleTests.lines(collisions, collect(unique + ".map(v -> \"a\")", same))).hasSize(1);
    }

    @Test
    public void distinguishesSortBeforeAndAfterLimit() {
        String one = METHOD.formatted("return labels.stream().limit(1).sorted().findFirst().orElse(\"\").length();");
        assertThat(RuleTests.lines(new SortedFindFirstRule(), one)).isEmpty();
        assertThat(RuleTests.lines(new SortedFindFirstRule(), one.replace("limit(1).", ""))).hasSize(1);
    }

    @Test
    public void followsOptionalLongRangeWithoutHidingAnOverflowingAlternative() {
        String source = METHOD.formatted("""
                OptionalLong price = flag ? OptionalLong.of(42L) : OptionalLong.empty();
                return (int)price.getAsLong();
                """);
        NarrowingCastRule rule = new NarrowingCastRule();
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("42L", "2147483648L"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("42L", "-2147483649L"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("42L", "-2147483648L"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("42L", "2147483647L"))).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("getAsLong()", "orElse(external)"))).hasSize(1);
        assertThat(RuleTests.lines(rule, source.replace("getAsLong()", "orElse(-1L)"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"labels.stream().flatMap(v -> v.lines()).limit(100)",
            "labels.stream().parallel()", "labels.parallelStream().map(String::length)", "Arrays.stream(chunks)",
            "labels.stream().limit(2).flatMap(v -> v.lines()).limit(2000)",
            "LongStream.range(0L, 2147483647L)", "IntStream.rangeClosed(0, 2147483646)",
            "LongStream.rangeClosed(0L, 2147483647L).skip(1)"})
    public void narrowsOnlyAfterABoundHasBeenEstablished(String source) {
        String code = METHOD.formatted("return (int) " + source + ".count();");
        assertThat(RuleTests.lines(new NarrowingCastRule(), code)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"labels.stream().limit(1).flatMap(v -> v.lines())",
            "LongStream.rangeClosed(0L, 2147483647L)", "LongStream.range(0L, 2147483648L)",
            "LongStream.range(Long.MIN_VALUE, Long.MAX_VALUE)", "IntStream.rangeClosed(0, 2147483647)"})
    public void detectsExpandingStagesAndTheInclusiveEndpoint(String source) {
        String code = METHOD.formatted("return (int) " + source + ".count();");
        assertThat(RuleTests.lines(new NarrowingCastRule(), code)).hasSize(1);
    }

    @Test
    public void countsDoNotWrapWhenTheAnalyzerChecksTheLimit() {
        long count = java.util.stream.LongStream.rangeClosed(0L, 2147483647L).count();
        assertThat(count).isEqualTo(2147483648L);
        assertThat((int) count).isNegative();
        assertThat(RuleTests.lines(new NarrowingCastRule(),
                METHOD.formatted("return (byte) labels.stream().limit(128).count();"))).hasSize(1);
        assertThat(RuleTests.lines(new NarrowingCastRule(),
                METHOD.formatted("return (byte) labels.stream().limit(127).count();"))).isEmpty();
    }
}

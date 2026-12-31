package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.performance.CopyOnWriteInLoopRule;
import ru.akvine.zond.rules.performance.LinkedListGetInLoopRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ListAccessPrecisionTest {
    private final LinkedListGetInLoopRule positions = new LinkedListGetInLoopRule();
    private final CopyOnWriteInLoopRule writes = new CopyOnWriteInLoopRule();

    @ParameterizedTest
    @ValueSource(strings = {"0", "index % 4", "values.size() - 1", "Math.min(index, 3)"})
    public void forwardedIndexCloseToEitherEndRemainsCheap(String index) {
        assertThat(RuleTests.lines(positions, forwarded("LinkedList", index))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"index", "values.size() / 2", "values.size() - index - 1"})
    public void usesActualImplementationAndPositionAcrossTwoMethods(String index) {
        assertThat(RuleTests.lines(positions, forwarded("LinkedList", index))).containsExactly(4);
        assertThat(RuleTests.lines(positions, forwarded("ArrayList", index))).isEmpty();
    }

    public static String forwarded(String type, String index) {
        return """
                import java.util.*;
                class Batch {
                    public static String value(List<String> rows, int position) {
                        return rows.get(position);
                    }
                    public static String at(int index, List<String> data) {
                        return value(data, index);
                    }
                    public void print(List<String> input) {
                        List<String> values = new %s<>(input);
                        for (int index = 0; index < values.size(); index++) {
                            report(at(%s, values));
                        }
                    }
                }
                """.formatted(type, index);
    }

    @Test
    public void tracksExecutedCallbacksMethodReferencesAndUnmodifiableViews() {
        String code = """
                import java.util.*;
                import java.util.stream.*;
                class Batch {
                    public void run(List<Integer> input) {
                        List<Integer> data = Collections.unmodifiableList(new LinkedList<>(input));
                        show(IntStream.range(0, data.size()).mapToObj(data::get).toList());
                        show(IntStream.range(0, data.size()).mapToObj(data::get).count());
                        show(IntStream.range(0, data.size()).mapToObj(i -> data.get(i)).findFirst());
                        show(IntStream.range(0, data.size()).mapToObj(i -> data.get(i)).toList());
                        show(IntStream.range(0, 3).mapToObj(data::get).toList());
                        IntStream.range(0, input.size()).mapToObj(i -> data.get(i));
                        if (data.size() <= 5) {
                            for (Integer index : input) {
                                show(data.get(index));
                            }
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(positions, code)).containsExactlyInAnyOrder(6, 9);
    }

    @Test
    public void copiesOnlyWhenActualCollectionEscapesTheLoop() {
        String code = """
                import java.util.*;
                import java.util.concurrent.*;
                class Registry {
                    public void fill(List<String> source) {
                        List<String> out = new CopyOnWriteArrayList<>();
                        List<String> alias = out;
                        source.forEach(alias::add);
                        for (String value : source) {
                            out.addLast(value);
                            alias.addAll(List.of(value));
                        }
                        source.stream().peek(out::add).count();
                        for (String value : source) {
                            List<String> local = new CopyOnWriteArrayList<>();
                            local.add(value);
                        }
                        for (String value : source) {
                            out.add(value);
                            break;
                        }
                        Set<String> copy = new CopyOnWriteArraySet<>(source);
                        source.forEach(copy::remove);
                    }
                }
                """;
        assertThat(RuleTests.lines(writes, code)).containsExactlyInAnyOrder(7, 9, 22);
    }

    @Test
    public void hiddenConcreteCollectionIsResolvedAtTheCaller() {
        String helper = """
                import java.util.*;
                public class Output {
                    public static void add(List<Integer> rows, int value) {
                        rows.add(value);
                    }
                }
                """;
        String caller = """
                import java.util.*;
                import java.util.concurrent.*;
                public class Report {
                    public List<Integer> run(List<Integer> values) {
                        List<Integer> result = new %s<>();
                        for (Integer item : values) {
                            Output.add(result, item);
                        }
                        return result;
                    }
                }
                """;
        assertThat(RuleTests.checkProject(writes, Map.of("Output.java", helper, "Report.java",
                caller.formatted("CopyOnWriteArrayList")))).hasSize(1);
        assertThat(RuleTests.checkProject(writes, Map.of("Output.java", helper, "Report.java",
                caller.formatted("ArrayList")))).isEmpty();
    }
}

package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.NullStreamSelectionRule;
import ru.akvine.zond.rules.logical.ParallelNullSelectionRule;

import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class StreamChoicePrecisionTest {
    private static final String HEADER = """
            import java.util.*;
            import java.util.function.*;
            import java.util.stream.*;
            import static java.util.Comparator.*;
            public class Sample {
            """;

    public static boolean failsSelecting(Class<?> type, String method) throws ReflectiveOperationException {
        try {
            type.getMethod(method).invoke(null);
            return false;
        } catch (InvocationTargetException failure) {
            assertThat(failure.getCause()).isInstanceOf(NullPointerException.class);
            StackTraceElement[] frames = failure.getCause().getStackTrace();
            return Arrays.stream(frames).anyMatch(frame -> frame.getClassName().equals("java.util.Optional")
                    && frame.getMethodName().equals("of"))
                    && Arrays.stream(frames).anyMatch(frame -> frame.getClassName().startsWith("java.util.stream.FindOps")
                    || frame.getClassName().startsWith("java.util.stream.ReduceOps"));
        }
    }

    @Test
    public void checksTheActualTerminalFailureAcrossOrdersAndReductions(@TempDir Path directory) throws Exception {
        List<String> sources = List.of("Stream.<String>empty()", "Stream.of((String)null)",
                "Stream.of(\"key\",null)", "Arrays.asList((String)null,\"more\").stream()",
                "Stream.of(\"first\",\"middle\",\"last\")", "Stream.of(\"x\",\"y\").map(x -> (String)null)");
        List<String> terminals = List.of("min(nullsFirst(naturalOrder()))", "max(nullsFirst(null))",
                "min(Comparator.<String>nullsLast(null).reversed())",
                "max(Collections.reverseOrder(Comparator.<String>nullsFirst(null)))",
                "min(Comparator.comparing(Function.identity(), Comparator.nullsFirst(null)))",
                "sorted(Comparator.<String>nullsFirst(null).thenComparing(naturalOrder())).findFirst()",
                "filter(Objects::nonNull).min(nullsFirst(null))", "map(Function.identity()).findFirst()",
                "dropWhile(Objects::nonNull).findFirst()", "takeWhile(Objects::isNull).findFirst()",
                "distinct().skip(1).findFirst()", "peek(value -> {}).findFirst()",
                "reduce((left, right) -> left)", "reduce((left, right) -> { return right; })",
                "reduce((left, right) -> right == null ? left : right)", "reduce((left, right) -> null)",
                "reduce(BinaryOperator.minBy(nullsFirst(null)))", "reduce(BinaryOperator.maxBy(nullsLast(null)))",
                "collect(Collectors.minBy(nullsFirst(null)))", "reduce((String)null, (left,right) -> null)");
        StringBuilder program = new StringBuilder(HEADER);
        int firstLine = Math.toIntExact(HEADER.lines().count()) + 1;
        int methods = 0;
        for (String source : sources) {
            for (String terminal : terminals) {
                program.append("public static Object run").append(methods++).append("() { return ")
                        .append(source).append('.').append(terminal).append("; }\n");
            }
        }
        program.append("}\n");
        Map<String, String> files = Map.of("Sample.java", program.toString());
        List<Integer> expected = new ArrayList<>();
        try (URLClassLoader loader = RuntimeSamples.compile(directory, files)) {
            Class<?> type = loader.loadClass("Sample");
            for (int i = 0; i < methods; i++) {
                if (failsSelecting(type, "run" + i)) {
                    expected.add(firstLine + i);
                }
            }
        }
        assertThat(expected.size()).isBetween(25, methods - 25);
        assertThat(RuleTests.checkProject(new NullStreamSelectionRule(), files))
                .extracting(Violation::line).containsExactlyInAnyOrderElementsOf(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "List.of((String)null).stream().findFirst()",
            "Set.of((String)null).stream().findAny()",
            "Optional.of((String)null).stream().findFirst()",
            "Stream.of(null).findFirst()",
            "Stream.of((String[])null).reduce((a,b)->null)",
            "Arrays.asList(null).stream().findFirst()",
            "Stream.of((String)null).min(null)",
            "Stream.of((String)null).reduce(BinaryOperator.minBy(null))",
            "Stream.of((String)null).reduce((String)null, (a,b)->null)"
    })
    public void distinguishesEarlierFailuresAndIdentityOverloads(String operation) {
        String source = HEADER + "public Object select() { return " + operation + "; }}";
        assertThat(RuleTests.check(new NullStreamSelectionRule(), source)).isEmpty();
    }

    @Test
    public void usesComparatorAtTimeOfInvocation() {
        String source = HEADER + """
                    public void select() {
                        Comparator<String> order = nullsLast(naturalOrder());
                        Comparator<String> copy = order;
                        order = nullsFirst(null);
                        Stream.of("one", null).min(copy);
                        Stream.of("one", null).min(order);
                        Stream.of("one", null).max(copy);
                        Stream.of("one", null).max(order);
                    }
                }
                """;
        assertThat(RuleTests.lines(new NullStreamSelectionRule(), source)).containsExactly(11, 12);
    }

    @ParameterizedTest
    @ValueSource(strings = {"findFirst()", "findAny()"})
    public void separatesConditionalParallelFailureFromDefiniteFailure(String terminal) {
        String source = HEADER + """
                    public void select() {
                        List<String> data = Arrays.asList("x", null);
                        data.parallelStream().TERMINAL;
                        data.parallelStream().sequential().TERMINAL;
                        data.parallelStream().filter(Objects::nonNull).TERMINAL;
                        data.parallelStream().limit(1).TERMINAL;
                        Stream.of((String)null, null).parallel().TERMINAL;
                        Stream<String> current = data.parallelStream();
                        current.sequential();
                        current.TERMINAL;
                        Stream<String> next = data.stream();
                        next.parallel();
                        next.TERMINAL;
                        Stream.concat(data.parallelStream(), Stream.of("ok")).TERMINAL;
                        try {
                            data.parallelStream().TERMINAL;
                        } catch (NullPointerException expected) {
                            return;
                        }
                    }
                }
                """.replace("TERMINAL", terminal);
        List<Violation> possible = RuleTests.check(new ParallelNullSelectionRule(), source);
        assertThat(possible).extracting(Violation::line).containsExactly(8, 18, 19);
        assertThat(possible).extracting(Violation::confidence).containsOnly(Confidence.SUSPICION);
        assertThat(RuleTests.lines(new NullStreamSelectionRule(), source)).containsExactly(12);
    }
}

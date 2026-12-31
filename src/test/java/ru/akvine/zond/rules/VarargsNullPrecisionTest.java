package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.NullStreamSelectionRule;
import ru.akvine.zond.rules.logical.NullVarargsArrayRule;

import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class VarargsNullPrecisionTest {
    private static final String HEADER = """
            import java.util.*;
            import java.util.stream.*;
            import java.util.concurrent.*;
            import static java.util.Arrays.asList;
            import static java.util.stream.Stream.of;
            public class Batch {
            """;

    public static boolean fails(Class<?> batch, int id) throws ReflectiveOperationException {
        try {
            batch.getMethod("run" + id).invoke(null);
            return false;
        } catch (InvocationTargetException failure) {
            assertThat(failure.getCause()).isInstanceOf(NullPointerException.class);
            return true;
        }
    }

    @Test
    public void verifiesArrayRankAndOverloadsAgainstCompilerAndRuntime(@TempDir Path directory) throws Exception {
        List<String> operations = List.of("Stream.of(%s)", "Arrays.asList(%s)", "of(%s)", "asList(%s)",
                "Collections.addAll(new ArrayList<>(), %s)");
        List<String> types = List.of("String", "String[]", "String[][]", "Object", "Object[]",
                "int[]", "int[][]", "int[][][]");
        StringBuilder program = new StringBuilder(HEADER);
        int first = Math.toIntExact(HEADER.lines().count()) + 1;
        int id = 0;
        for (String type : types) {
            for (String operation : operations) {
                for (String input : List.of("value", "(" + type + ")null", "copy", "(Object)value")) {
                    program.append("public static Object run").append(id++).append("() { ")
                            .append(type).append(" value = null; ").append(type).append(" copy = value; return ")
                            .append(operation.formatted(input)).append("; }\n");
                }
            }
        }
        program.append("}\n");
        Map<String, String> files = Map.of("Batch.java", program.toString());
        List<Integer> expected = new ArrayList<>();
        try (URLClassLoader loader = RuntimeSamples.compile(directory, files)) {
            Class<?> type = loader.loadClass("Batch");
            for (int i = 0; i < id; i++) {
                if (fails(type, i)) {
                    expected.add(first + i);
                }
            }
        }
        assertThat(expected).hasSize(75);
        assertThat(RuleTests.checkProject(new NullVarargsArrayRule(), files))
                .extracting(Violation::line).containsExactlyInAnyOrderElementsOf(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Stream.<String[]>of((String[][]) null)",
            "Stream.<int[]>of((int[][]) null)",
            "Arrays.<int[][]>asList((int[][][]) null)",
            "java.util.stream.IntStream.of(null)",
            "DoubleStream.of((double[]) null)",
            "LongStream.of((long[]) null)",
            "Stream.of(((null)))",
            "Collections.addAll(new ArrayList<>(), null)",
            "CompletableFuture.allOf((CompletableFuture<?>[]) null)",
            "CompletableFuture.anyOf(null)"
    })
    public void checksExplicitArrayArgumentsAndSkipsHandledExceptions(String expression) {
        String body = HEADER + "public Object read() { return " + expression + "; }}";
        assertThat(RuleTests.lines(new NullVarargsArrayRule(), body)).containsExactly(7);
        String guarded = HEADER + "public Object read() { try { return " + expression
                + "; } catch (NullPointerException expected) { return null; } }}";
        assertThat(RuleTests.lines(new NullVarargsArrayRule(), guarded)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Stream.<int[]>of((int[]) null)", "Stream.<String[]>of((String[]) null)",
            "Stream.<Object[]>of((int[][]) null)", "Stream.of((int[]) null)",
            "Arrays.<String[]>asList((String[]) null).stream()", "Stream.of((Object) (String[]) null)"
    })
    public void singleNullElementFailsWhenSelectedInsteadOfAtConstruction(String source) {
        String body = HEADER + "public Object read() { return " + source + ".findFirst(); }}";
        assertThat(RuleTests.lines(new NullVarargsArrayRule(), body)).isEmpty();
        assertThat(RuleTests.lines(new NullStreamSelectionRule(), body)).containsExactly(7);
    }

    @Test
    public void recordsCurrentValueAndUsesOnlyExactMethodBodies() {
        String body = HEADER + """
                    public static String[] empty() { return null; }
                    public static String missing() { return null; }
                    public static class Source {
                        public String[] read() { return null; }
                    }
                    public static final class OverrideSource extends Source {
                        public String[] read() { return new String[0]; }
                    }
                    public void check() {
                        String[] array = empty();
                        String[] alias = array;
                        array = new String[]{"value"};
                        Stream.of(array);
                        Stream.of(alias);
                        Arrays.asList(empty());
                        Stream.of(missing()).findFirst();
                        Source source = new OverrideSource();
                        Stream.of(source.read());
                        if (alias != null) {
                            Stream.of(alias);
                        }
                    }
                }
                """;
        Map<String, String> files = Map.of("Batch.java", body);
        assertThat(RuleTests.checkProject(new NullVarargsArrayRule(), files))
                .extracting(Violation::line).containsExactly(20, 21);
        assertThat(RuleTests.checkProject(new NullStreamSelectionRule(), files))
                .extracting(Violation::line).containsExactly(22);
    }

    @Test
    public void ignoresUserFactoriesWithMatchingNames() {
        String body = HEADER + """
                    public static class Stream {
                        public static Stream of(Object input) { return new Stream(); }
                        public Object findFirst() { return null; }
                    }
                    public void check() {
                        Stream.of(null).findFirst();
                        Stream.of((String)null).findFirst();
                    }
                }
                """;
        Map<String, String> files = Map.of("Batch.java", body);
        assertThat(RuleTests.checkProject(new NullVarargsArrayRule(), files)).isEmpty();
        assertThat(RuleTests.checkProject(new NullStreamSelectionRule(), files)).isEmpty();
    }
}

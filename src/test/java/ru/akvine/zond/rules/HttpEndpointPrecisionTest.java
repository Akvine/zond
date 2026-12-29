package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class HttpEndpointPrecisionTest {
    private static final String PROGRAM = """
            package probes;
            import java.util.*;
            import java.util.stream.*;
            public class %s {
                public @interface FeignClient {}
                public @interface GetExchange {}
                public @interface GET {}
                public @interface RequestLine {}
                %s
                public static boolean run() {
                    int[] counter = new int[1];
                    Gateway remote = input -> { counter[0]++; return 1; };
                    load(remote, new int[]{1,2,3}, List.of(1,2,3), IntStream.range(1,4), List.of("a","b","c"));
                    return counter[0] > 1;
                }
                public static void load(Gateway gateway, int[] numbers, List<Integer> items,
                                        IntStream values, List<String> names) {
                    %s;
                }
            }
            """;

    public static void sample(Map<String, String> samples, String declaration, String source, String method) {
        for (String action : List.of("gateway::" + method, "x -> gateway." + method + "(x)")) {
            String name = "HttpDispatch" + samples.size();
            String body = source + ".map(" + action + ").toArray()";
            samples.put("probes/" + name + ".java", PROGRAM.formatted(name, declaration, body));
        }
    }

    public static void verify(Path temp, Map<String, String> samples) throws Exception {
        List<String> errors = new ArrayList<>();
        try (URLClassLoader compiled = RuntimeSamples.compile(temp, samples)) {
            for (Map.Entry<String, String> sample : samples.entrySet()) {
                String type = sample.getKey().replace(".java", "").replace('/', '.');
                boolean repeated = (boolean) compiled.loadClass(type).getMethod("run").invoke(null);
                List<Violation> findings = RuleTests.check(new HttpCallInLoopRule(), sample.getValue());
                if (findings.size() != (repeated ? 1 : 0)) {
                    errors.add(type + " expected=" + repeated + " " + sample.getValue().lines()
                            .filter(line -> line.contains("fetch(") || line.contains(".map(")).toList());
                }
            }
        }
        assertThat(errors).isEmpty();
    }

    @Test
    public void defaultMethodsMayDelegateToAnEndpoint(@TempDir Path temp) throws Exception {
        Map<String, String> samples = new LinkedHashMap<>();
        for (String annotation : List.of("@GetExchange", "@GET", "@RequestLine")) {
            String definition = """
                    public interface Parent {
                        %s int fetch(int key);
                        public default int local(int value) { return value + 1; }
                        public default int load(int value) { return fetch(value); }
                        public default int read(int value) { return this.fetch(value); }
                        public default int copy(int value) { return local(value); }
                    }
                    """.formatted(annotation);
            for (String declaration : List.of(definition.replace("Parent", "Gateway"),
                    definition + "public interface Gateway extends Parent {}")) {
                for (String method : List.of("fetch", "local", "load", "read", "copy")) {
                    sample(samples, declaration, "items.stream()", method);
                }
            }
        }
        verify(temp, samples);
    }

    public static void overload(Map<String, String> samples, String source, String first, String second) {
        for (boolean swap : List.of(false, true)) {
            String declaration = """
                    @FeignClient public interface Gateway {
                        int fetch(%s key);
                        public default int fetch(%s key) { return 1; }
                    }
                    """.formatted(swap ? second : first, swap ? first : second);
            sample(samples, declaration, source, "fetch");
        }
    }

    @Test
    public void primitiveWideningPrecedesBoxingAndReferencesPrecedeUnboxing(@TempDir Path temp) throws Exception {
        Map<String, String> samples = new LinkedHashMap<>();
        for (String source : List.of("IntStream.rangeClosed(1,3)", "values", "IntStream.of(1,2,3)",
                "Arrays.stream(numbers)", "Arrays.stream(new int[]{1,2,3})", "names.stream().mapToInt(String::length)",
                "List.of(1,2,3).stream()", "items.stream()", "IntStream.range(1,4).boxed()",
                "Stream.of(1,2,3)", "Arrays.asList(1,2,3).stream()")) {
            overload(samples, source, "int", "Integer");
            overload(samples, source, "long", "Integer");
            overload(samples, source, "int", "String");
            overload(samples, source, "long", "double");
            overload(samples, source, "Object", "int");
            overload(samples, source, "int", "Number");
        }
        overload(samples, "LongStream.range(1,4)", "double", "Long");
        overload(samples, "DoubleStream.of(1,2,3)", "Double", "double");
        overload(samples, "List.of(1L,2L,3L).stream()", "long", "Number");
        overload(samples, "Stream.of(\"a\",\"b\",\"c\")", "CharSequence", "Object");
        verify(temp, samples);
    }

    @Test
    public void declaredOwnerResolvesAmbiguousSimpleNames() {
        Map<String, String> files = Map.of(
                "api/Gateway.java", """
                        package api;
                        @FeignClient public interface Gateway {
                            int fetch(int key);
                            public default int size(int key) { return key + 1; }
                        }
                        """,
                "local/Gateway.java", """
                        package local;
                        public interface Gateway { int fetch(int key); }
                        """,
                "batch/Import.java", """
                        package batch;
                        import api.Gateway;
                        public class Import {
                            public void load(Gateway first, local.Gateway second, List<Integer> ids) {
                                ids.stream().map(first::fetch).toList();
                                ids.stream().map(second::fetch).toList();
                                ids.stream().map(first::size).toList();
                                ids.forEach(v -> first.fetch(v));
                                ids.forEach(v -> second.fetch(v));
                            }
                        }
                        """);
        assertThat(RuleTests.checkProject(new HttpCallInLoopRule(), files))
                .extracting(Violation::line).containsExactlyInAnyOrder(5, 8);
    }
}

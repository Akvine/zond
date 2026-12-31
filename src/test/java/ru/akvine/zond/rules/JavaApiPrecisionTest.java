package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.JavaAssignmentRule;
import ru.akvine.zond.rules.logical.JdkInvocationRule;
import ru.akvine.zond.rules.logical.JdkReleaseRule;
import ru.akvine.zond.rules.support.javaapi.JdkMembers;
import ru.akvine.zond.rules.support.javaapi.ReleaseArchive;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

public class JavaApiPrecisionTest {
    @TempDir
    private Path root;

    public static void add(Map<String, String> programs, String method) {
        String name = "Probe" + programs.size();
        String path = "src/main/java/probes/" + name + ".java";
        String code = """
                package probes;
                import java.util.*;
                public class %s {
                    public %s
                }
                """.formatted(name, method);
        programs.put(path, code);
    }

    public void compare(Map<String, String> programs, int release, ContextRule rule, TextFile build) throws IOException {
        Set<String> rejected = CompilerCases.failed(root.resolve("classes" + release), release, programs);
        assertThat(rejected).hasSizeLessThan(programs.size());
        if (release < 21 || !(rule instanceof JdkReleaseRule)) {
            assertThat(rejected).isNotEmpty();
        }
        ScanContext context = new ScanContext(root, RuleTests.project(programs), List.of(),
                build == null ? List.of() : List.of(build));
        List<Violation> issues = rule.checkContext(context);
        Set<String> found = issues.stream().map(issue -> issue.file().toString().replace('\\', '/'))
                .collect(Collectors.toSet());
        Set<String> differences = new TreeSet<>();
        programs.forEach((path, source) -> {
            if (found.contains(path) != rejected.contains(path)) {
                differences.add((found.contains(path) ? "лишнее" : "пропуск") + " " + source.lines()
                        .filter(line -> line.startsWith("    public ")).findFirst().orElseThrow().strip());
            }
        });
        assertThat(differences).as(rule.code() + " JDK " + release).isEmpty();
    }

    @Test
    public void verifiesAssignmentConversionsAndReturnValues() throws IOException {
        Map<String, String> programs = new LinkedHashMap<>();
        List<String> targets = List.of("String", "int", "Number", "Integer", "long", "Long", "Byte", "char",
                "boolean", "CharSequence", "Object[]", "String[]", "List<String>", "Iterable<Number>");
        for (String target : targets) {
            for (String expression : List.of("data", "null", "0", "127", "128", "256", "-1", "'A'", "8L", "true",
                    "new StringBuilder()", "new int[0]", "new String[2]", "List.of(1,2)", "List.of(\"A\")",
                    "Integer.parseInt(\"9\")", "String.valueOf(9)")) {
                add(programs, target + " value(int data) { return " + expression + "; }");
            }
        }
        for (String method : List.of(
                "void write(int input) { String text = input; }",
                "void write(String input) { int text; text = input; }",
                "void write(List<Integer> input) { List<String> text = input; }",
                "void write(List<Integer> input) { Collection<? extends Number> text = input; }",
                "int read() { return; }",
                "void read() { return true; }",
                "int size() { Runnable r = () -> { return; }; return 1; }",
                "Map<String, Long> create() { return Map.of(\"a\", 1); }",
                "Map<String, Number> create() { return Map.of(\"a\", 1); }",
                "String select(Map<Integer, String> map) { return map.get(1); }",
                "String select(Map<Integer, Long> map) { return map.get(1); }",
                "short limit() { final int n = 5; return n + 4; }",
                "int count(int... points) { return points.length; }")) {
            add(programs, method);
        }
        compare(programs, 21, new JavaAssignmentRule(), null);
    }

    @Test
    public void comparesOverloadsConstructorsVarargsAndSyntheticBridgesWithJavac() throws IOException {
        Map<String, String> programs = new LinkedHashMap<>();
        for (String call : List.of("text.substring(0)", "text.substring(0L)", "text.subString(1)", "text.compareTo(3)",
                "text.compareTo(text)", "text.repeat(true)", "String.substring(1)", "String.valueOf(22)",
                "String.format(\"%s\", 1)", "String.format(null, \"x\")", "Integer.parseInt(\"4\", 10)",
                "Integer.parseInt(4)", "worker.append(null, 1, 1)", "worker.setCharAt(1, 'a')",
                "worker.setLength(1)", "worker.chars()", "worker.charAt(0)", "worker.length()", "worker.isEmpty()",
                "values.add(1)", "values.add(0, text)", "values.forEach(x -> {})", "values.forEach(() -> {})",
                "values.forEach(System.out::println)", "values.get(1)", "values.get(1L)", "values.remove(text)",
                "values.addAll(List.of(text))", "values.addAll(List.of(1))", "keys.put(\"k\", 1)",
                "keys.put(1, \"k\")", "keys.computeIfAbsent(text, key -> 1)", "keys.computeIfAbsent(text, () -> 1)",
                "new StringBuilder(() -> {})", "new StringBuilder(text)", "new java.time.Instant()",
                "new String(null)", "new ArrayList<String>(2)", "new ArrayList<String>(true)",
                "new StringBuffer().insert((Integer)null,true)", "new int[3].clone()",
                "java.util.stream.Stream.of(1).map(Object::toString)", "System.out.println(text)",
                "new java.util.StringJoiner(\"-\").add(text)", "new StringBuilder().append(text).reverse()")) {
            add(programs, "void invoke(String text, StringBuilder worker, List<String> values, Map<String, Integer> keys)"
                    + " throws Exception { " + call + "; }");
        }
        compare(programs, 21, new JdkInvocationRule(), null);
        assertThat(JdkMembers.of(StringBuilder.class).methods("length")).hasSize(1);
        assertThat(JdkMembers.of(String.class).methods("compareTo")).hasSize(1);
    }

    @Test
    public void verifiesPublicApiAgainstFourCompilerReleases() throws IOException {
        Map<String, String> programs = new LinkedHashMap<>();
        List<String> calls = List.of("text.strip()", "text.isEmpty()", "text.repeat(3)", "text.indent(1)",
                "text.chars()", "text.splitWithDelimiters(\"a\", 1)", "values.reversed()", "values.getFirst()",
                "values.toArray(String[]::new)", "values.stream().toList()", "values.stream().count()",
                "Arrays.asList(text)", "List.of()", "List.copyOf(values)", "new StringBuilder().length()",
                "new StringBuilder().isEmpty()", "Optional.empty().orElseThrow()",
                "Optional.empty().orElseThrow(RuntimeException::new)", "Thread.onSpinWait()", "Thread.ofVirtual()",
                "Thread.sleep(1L)", "Thread.sleep(java.time.Duration.ofSeconds(1))", "java.util.HexFormat.of()",
                "new java.io.FileReader(file)", "new java.io.FileReader(file,java.nio.charset.StandardCharsets.UTF_8)",
                "java.util.function.Function<String, String> strip = String::strip");
        for (String call : calls) {
            add(programs, "void invoke(String text, List<String> values, java.io.File file) throws Exception { " + call + "; }");
        }
        for (int version : List.of(8, 11, 17, 21)) {
            TextFile build = version == 8 || version == 17 ? pom("pom.xml", version)
                    : gradle("build.gradle.kts", "options.release.set(" + version + ")");
            compare(programs, version, new JdkReleaseRule(), build);
        }
    }

    @Test
    public void usesOnlyTheLocalCompilerModelAndNeverGuessesAnUnknownPlatform() {
        String source = "public class Port { public String clean(String input) { return input.strip(); } }";
        List<SourceFile> files = new ArrayList<>();
        for (String module : List.of("modern", "legacy", "unknown", "targetOnly", "other")) {
            files.add(RuleTests.parse(Path.of(module, "src/main/java/Port.java"), source));
        }
        files.add(RuleTests.parse(Path.of("legacy/src/test/java/PortTest.java"), source));
        List<TextFile> builds = List.of(pom("modern/pom.xml", 21), pom("legacy/pom.xml", 8),
                gradle("unknown/build.gradle", "options.release.set(dynamicVersion())"),
                gradle("targetOnly/build.gradle", "targetCompatibility = 8"));
        ScanContext context = new ScanContext(root, files, List.of(), builds);
        assertThat(new JdkReleaseRule().checkContext(context)).extracting(Violation::file)
                .containsExactly(files.get(1).path());
        try (ReleaseArchive absent = new ReleaseArchive(root.resolve("missing.sym"))) {
            assertThat(absent.symbols(8)).isNull();
        }
    }

    @Test
    public void ignoresShadowedNamesUnknownReceiversAndExtensionMethods() {
        for (String code : List.of(
                "class String { public void call() { String s = new String(); s.nonStandard(); } }",
                "class Local<String> { public void call(String text) { text.read(); } }",
                "import vendor.List; class Local { public void call(List list) { list.run(); } }",
                "class Local { public void call(External type) { type.missing(); } }",
                "@ExtensionMethod(Helpers.class) class Local { public void call(String text) { text.sql(); } }",
                "class Local { public void call(java.lang.invoke.MethodHandle handle) { handle.invokeExact(1, 2); } }")) {
            assertThat(RuleTests.check(new JdkInvocationRule(), code)).as(code).isEmpty();
        }
    }

    public TextFile pom(String path, int version) {
        String xml = """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>example</groupId>
                    <artifactId>probe</artifactId>
                    <version>1</version>
                    <properties>
                        <maven.compiler.release>%d</maven.compiler.release>
                    </properties>
                </project>
                """.formatted(version);
        return new TextFile(root.resolve(path), xml.lines().toList(), TextFileType.POM);
    }

    public TextFile gradle(String path, String line) {
        return new TextFile(root.resolve(path), List.of("plugins { id 'java' }", "compileJava {", line, "}"),
                TextFileType.GRADLE);
    }

    @Test
    public void checksProtectedPlatformMethodsAndConstantsNamedLikeTypes() throws IOException {
        Map<String, String> programs = new LinkedHashMap<>();
        programs.put("app/Child.java", """
                package app;
                public class Child extends Base {
                    static { ClassLoader.registerAsParallelCapable(); }
                }
                """);
        programs.put("app/Base.java", """
                package app;
                public class Base extends java.security.SecureClassLoader {
                    static { ClassLoader.registerAsParallelCapable(); }
                }
                """);
        programs.put("app/Plain.java", """
                package app;
                public class Plain { static { ClassLoader.registerAsParallelCapable(); } }
                """);
        programs.put("app/Part.java", """
                package app;
                import java.net.URI;
                public enum Part {
                    URI { public boolean isReserved() { return false; } };
                    public abstract boolean isReserved();
                    public static boolean allowed() { return !URI.isReserved(); }
                }
                """);
        programs.put("app/Worker.java", """
                package app;
                import java.net.URI;
                public class Worker { public boolean allowed() { return URI.isReserved(); } }
                """);
        compare(programs, 21, new JdkInvocationRule(), null);
    }

    @Test
    public void distinguishesSubtypeBoundsAndContravariantConsumers() throws IOException {
        Map<String, String> programs = new LinkedHashMap<>();
        for (String action : List.of("out.addAll(List.of(1,2L))", "out.addAll(List.of(true))", "out.addAll(strings)",
                "out.addAll(integers)", "out.forEach(sink)", "out.forEach(text)",
                "out.addAll(Arrays.asList(2.0))", "out.addAll(Collections.singletonList(\"bad\"))")) {
            add(programs, "void merge(List<Number> out, List<String> strings, Set<Integer> integers,"
                    + " java.util.function.Consumer<Object> sink, java.util.function.Consumer<String> text) { "
                    + action + "; }");
        }
        compare(programs, 21, new JdkInvocationRule(), null);
    }

    @Test
    public void handlesRawTypesWithoutErasingWildcardOrDiamondResults() throws IOException {
        Map<String, String> reads = new LinkedHashMap<>();
        for (String method : List.of(
                "String read(java.util.concurrent.atomic.AtomicReference ref) { return ref.get(); }",
                "Object read(java.util.concurrent.atomic.AtomicReference ref) { return ref.get(); }",
                "String read(java.util.concurrent.atomic.AtomicReference<String> ref) { return ref.get(); }",
                "String read(Map raw, Object key) { return raw.get(key); }",
                "Object read(Map raw, Object key) { return raw.get(key); }",
                "String read(List<? extends String> list) { return list.get(0); }",
                "String read() { return new java.util.concurrent.atomic.AtomicReference<>(\"name\").get(); }",
                "Integer read(NavigableMap map) { return map.firstKey(); }",
                "String read(java.time.LocalDateTime time, java.time.temporal.TemporalQuery query) { return time.query(query); }")) {
            add(reads, method);
        }
        compare(reads, 21, new JavaAssignmentRule(), null);
        Map<String, String> calls = new LinkedHashMap<>();
        add(calls, "void put(EnumMap map, Object key) { map.put(key, \"a\"); }");
        add(calls, "void put(EnumMap<Thread.State, String> map, Object key) { map.put(key, \"a\"); }");
        add(calls, "void put(EnumMap<Thread.State, String> map, Thread.State key) { map.put(key, \"a\"); }");
        add(calls, "void put(String value, Object key) { value.compareTo(key); }");
        add(calls, "void put(java.util.concurrent.DelayQueue queue) { queue.offer(1.75); }");
        add(calls, "void put(java.util.concurrent.DelayQueue queue) { queue.put((CharSequence)null); }");
        compare(calls, 21, new JdkInvocationRule(), null);
    }

    @Test
    public void erasesResultsOfUncheckedCallsWithNestedWildcards() throws IOException {
        Map<String, String> programs = new LinkedHashMap<>();
        for (String service : List.of("ExecutorService", "ForkJoinPool", "AbstractExecutorService")) {
            for (String input : List.of("Collection", "Collection<java.util.concurrent.Callable<Boolean>>",
                    "List<java.util.concurrent.Callable<Boolean>>")) {
                for (String output : List.of("Object", "Boolean", "boolean")) {
                    for (String timeout : List.of("", ", 5L, java.util.concurrent.TimeUnit.SECONDS")) {
                        add(programs, output + " take(java.util.concurrent." + service + " pool, " + input
                                + " tasks) throws Exception { return pool.invokeAny(tasks" + timeout + "); }");
                    }
                }
            }
        }
        add(programs, "String first(List raw) { return Collections.max(raw, null); }");
        add(programs, "String first(List<String> terms) { return Collections.max(terms, null); }");
        add(programs, "Object first(List raw) { return Collections.max(raw, null); }");
        compare(programs, 21, new JavaAssignmentRule(), null);
    }
}

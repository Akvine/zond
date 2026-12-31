package ru.akvine.zond.rules;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.MapperPerCallRule;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

public class MapperLifetimePrecisionTest {
    private static final String PROGRAM = """
            import java.util.*;
            import java.util.function.*;
            import java.util.stream.*;
            import com.fasterxml.jackson.core.JsonFactory;
            import com.fasterxml.jackson.databind.*;
            import com.fasterxml.jackson.databind.json.JsonMapper;
            import com.fasterxml.jackson.dataformat.xml.XmlMapper;
            import com.google.gson.*;
            import javax.xml.parsers.*;
            import javax.xml.stream.*;
            public class Batch {
                public static final ObjectMapper BASE = new ObjectMapper();
                public static void accept(Object value) {}
                public static void run() throws Exception {
                    %s
                }
                %s
            }
            """;

    public static List<Violation> check(String code, String declarations) {
        return RuleTests.check(new MapperPerCallRule(), PROGRAM.formatted(code, declarations));
    }

    public static List<Violation> check(String code) {
        return check(code, "");
    }

    @ParameterizedTest
    @ValueSource(strings = {"new ObjectMapper()", "JsonMapper.builder().build()", "new XmlMapper()",
            "XmlMapper.builder().build()", "BASE.copy()", "BASE.copyWith(new JsonFactory())",
            "new GsonBuilder().serializeNulls().create()", "tools.jackson.databind.json.JsonMapper.builder().build()",
            "tools.jackson.databind.json.JsonMapper.shared().rebuild().build()", "DocumentBuilderFactory.newNSInstance()",
            "SAXParserFactory.newDefaultNSInstance()", "XMLInputFactory.newFactory()",
            "javax.xml.transform.TransformerFactory.newDefaultInstance()"})
    public void detectsTheConstructionAndChecksTheNumberOfExecutions(String factory) {
        String loop = "for (int i = 0; i < 80; i++) { accept(" + factory + "); }";
        assertThat(check(loop)).as(factory).hasSize(1);
        assertThat(check(loop.replace("); }", "); break; }"))).as(factory).isEmpty();
        assertThat(check(loop.replace("accept(", "if (i == 3) { accept(") + "}")).as(factory).isEmpty();
        assertThat(check("Object value = " + factory + "; for (int i = 0; i < 80; i++) { accept(value); }")).isEmpty();
        assertThat(check("for (int i = 0; i < 80; i++) { accept(make()); }",
                "public static Object make() { return " + factory + "; }")).hasSize(1);
    }

    @Test
    public void distinguishesBuildersThatReuseTheirProduct() {
        Supplier<JsonMapper> jackson = JsonMapper.builder()::build;
        Supplier<Gson> gson = new GsonBuilder()::create;
        assertThat(jackson.get()).isNotSameAs(jackson.get());
        assertThat(gson.get()).isNotSameAs(gson.get());
        assertThat(JsonMapper.shared()).isSameAs(JsonMapper.shared());
        String code = """
                Supplier<?> supplier = %s;
                for (int i = 0; i < 20; i++) { accept(supplier.get()); }
                """;
        assertThat(check(code.formatted("tools.jackson.databind.json.JsonMapper.builder()::build"))).hasSize(1);
        assertThat(check(code.formatted("new GsonBuilder()::create"))).hasSize(1);
        assertThat(check(code.formatted("JsonMapper.builder()::build"))).isEmpty();
        assertThat(check(code.formatted("tools.jackson.databind.json.JsonMapper::shared"))).isEmpty();
        assertThat(check(code.formatted("BASE::copy"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"new ObjectMapper()", "JsonMapper.builder().build()", "new GsonBuilder().create()",
            "tools.jackson.databind.json.JsonMapper.builder().build()", "BASE.copy()", "XMLInputFactory.newFactory()"})
    public void distinguishesConstantCacheKeysFromChangingOrEvictedKeys(String factory) {
        String code = """
                Map<Integer, Object> cache = new HashMap<>();
                for (int i = 0; i < 16; i++) {
                    accept(cache.computeIfAbsent(3, key -> %s));
                }
                """.formatted(factory);
        assertThat(check(code)).isEmpty();
        assertThat(check(code.replace("Absent(3", "Absent(i"))).hasSize(1);
        assertThat(check(code.replace("accept(cache", "cache.clear(); accept(cache"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ObjectMapper::new", "BASE::copy", "new GsonBuilder()::create",
            "DocumentBuilderFactory::newInstance", "() -> new ObjectMapper()"})
    public void inspectsDemandInsteadOfCountingCallbackDeclarations(String factory) {
        String stream = "Stream.generate(" + factory + ")";
        assertThat(check("accept(" + stream + ".limit(12).toList());")).hasSize(1);
        assertThat(check(stream + ".limit(12);")).isEmpty();
        assertThat(check("accept(" + stream + ".findFirst());")).isEmpty();
        assertThat(check("accept(" + stream + ".limit(1).toList());")).isEmpty();
        assertThat(check("accept(" + stream + ".skip(3).findFirst());")).hasSize(1);
        String field = "public static final Supplier<?> CREATE = " + factory + ";";
        assertThat(check("for (int i = 0; i < 32; i++) { accept(CREATE.get()); }", field)).hasSize(1);
        assertThat(check("accept(CREATE.get());", field)).isEmpty();
        assertThat(check("for (int i = 0; i < 32; i++) { accept(cache.get()); }",
                "public static final ThreadLocal<?> cache = ThreadLocal.withInitial(" + factory + ");")).isEmpty();
    }

    @Test
    public void checksOptionalAndStreamDemandAndNeverTreatsAReaderAsAMapperCopy() {
        String code = """
                Optional<ObjectMapper> source = Optional.of(BASE);
                for (int i = 0; i < 80; i++) {
                    accept(source.orElseGet(() -> new ObjectMapper()));
                    accept(BASE.reader());
                    accept(BASE.writer());
                }
                accept(IntStream.range(0, 80).mapToObj(i -> new ObjectMapper()).count());
                """;
        assertThat(check(code)).isEmpty();
        assertThat(check(code.replace("Optional.of(BASE)", "Optional.empty()"))).hasSize(1);
        assertThat(check(code.replace(".count()", ".toList()"))).hasSize(1);
        assertThat(RuleTests.check(new MapperPerCallRule(8), PROGRAM.formatted(code, ""))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"public Object mapper = new ObjectMapper();",
            "public Object mapper = create(); public static Object create() { return new ObjectMapper(); }",
            "public Object mapper; public Worker() { mapper = new ObjectMapper(); }",
            "public Worker() { this(0); } public Worker(int i) { accept(new ObjectMapper()); }",
            "public Object mapper; public Worker() { mapper = create(); } public Object create() { return new ObjectMapper(); }",
            "{ accept(new ObjectMapper()); }"})
    public void followsConstructionOfTheEnclosingInstance(String member) {
        String worker = "public static class Worker { " + member + " }";
        assertThat(check("for (int i = 0; i < 80; i++) { accept(new Worker()); }", worker)).hasSize(1);
        assertThat(check("Worker w = new Worker(); for (int i = 0; i < 80; i++) { accept(w); }", worker)).isEmpty();
    }

    @Test
    public void avoidsUnusedOverloadsAndSharedFields() {
        String worker = """
                public static class Worker {
                    public static final ObjectMapper SHARED = new ObjectMapper();
                    public Worker(int i) { accept(SHARED); }
                    public Worker(String text) { accept(new ObjectMapper()); }
                }
                """;
        String code = "for (int i = 0; i < 80; i++) { accept(new Worker(i)); }";
        assertThat(check(code, worker)).isEmpty();
        assertThat(check(code.replace("Worker(i)", "Worker(Integer.toString(i))"), worker)).hasSize(1);
        assertThat(check("accept(Stream.of(\"a\", \"b\", \"c\").map(Worker::new).toList());",
                worker.replace("public Worker(int i) { accept(SHARED); }", ""))).hasSize(1);
    }

    @Test
    public void excludesShadowedProjectTypesAndRecognizesQualifiedFactories() {
        String code = """
                for (int i = 0; i < 50; i++) {
                    accept(new ObjectMapper());
                    accept(new GsonBuilder().create());
                    accept(DocumentBuilderFactory.newInstance());
                }
                """;
        String classes = """
                public static class ObjectMapper {}
                public static class GsonBuilder { public Object create() { return this; } }
                public static class DocumentBuilderFactory {
                    public static Object newInstance() { return new DocumentBuilderFactory(); }
                }
                """;
        assertThat(check(code, classes)).isEmpty();
        assertThat(check(code.replace("new ObjectMapper()", "new com.fasterxml.jackson.databind.ObjectMapper()"),
                classes)).hasSize(1);
    }

    @Test
    public void reportsTheFactorySiteAndOnlyStructuralStepsAcrossFiles() {
        Map<String, String> sources = Map.of("Codec.java", """
                import jakarta.xml.bind.JAXBContext;
                public class Codec {
                    public static JAXBContext create() throws Exception {
                        return JAXBContext.newInstance("private-schema");
                    }
                }
                """, "Export.java", """
                public class Export {
                    public static void run() throws Exception {
                        for (int i = 0; i < 80; i++) {
                            Codec.create();
                        }
                    }
                }
                """);
        MapperPerCallRule rule = new MapperPerCallRule();
        assertThat(RuleTests.checkProject(rule, sources)).singleElement().satisfies(finding -> {
            assertThat(finding.steps()).isEmpty();
            assertThat(finding.message()).contains("JAXBContext", "Unmarshaller").doesNotContain("private-schema");
        });
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.checkProject(rule, sources)).singleElement().satisfies(finding -> {
            assertThat(finding.steps()).extracting(step -> step.file().getFileName().toString() + "#" + step.line())
                    .containsExactly("Export.java#4", "Codec.java#4");
            assertThat(finding.steps()).extracting(Violation.Step::action)
                    .noneMatch(label -> label.contains("private-schema"));
        });
    }

    @Test
    public void doesNotSuggestDiscardingBuilderConfigurationOrSharingRequestState() {
        String code = """
                import com.google.gson.Gson;
                import com.google.gson.GsonBuilder;
                public class Codec {
                    public Gson encode(Object adapter) {
                        GsonBuilder builder = new GsonBuilder();
                        builder.registerTypeAdapter(Data.class, adapter).create();
                        return builder.create();
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(new MapperPerCallRule(), code);
        assertThat(findings).extracting(Violation::line).containsExactly(6, 7);
        assertThat(findings.getFirst().message()).contains("отбрасывается", "сохранив");
        assertThat(findings.getLast().message()).contains("состояние конкретного запроса");
    }

    @Test
    public void recognizesKnownRelocationWithoutMatchingArbitraryVendorPackages() {
        String code = """
                import org.testcontainers.shaded.com.fasterxml.jackson.databind.ObjectMapper;
                class Reader {
                    public void read(List<String> rows) {
                        rows.forEach(row -> new ObjectMapper().readTree(row));
                    }
                }
                """;
        assertThat(RuleTests.lines(new MapperPerCallRule(), code)).containsExactly(4);
        assertThat(RuleTests.lines(new MapperPerCallRule(), code.replace("org.testcontainers.shaded", "my.vendor"))).isEmpty();
    }
}

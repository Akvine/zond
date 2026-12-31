package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.rules.streams.SkippedStreamWriteRule;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class StreamDemandPrecisionTest {
    private static final String PROGRAM = """
            package probes;
            import java.util.*;
            import java.util.stream.*;
            import java.util.concurrent.atomic.AtomicInteger;
            public class %s {
                public @interface %s {}
                @%s public interface %s { int save(int key); }
                public static int run() {
                    AtomicInteger calls = new AtomicInteger();
                    %s gateway = key -> { calls.incrementAndGet(); return key; };
                    execute(gateway, new int[]{1,2,3,4,5}, List.of(1,2,3,4,5));
                    return calls.get();
                }
                public static void execute(%s gateway, int[] ids, List<Integer> items) {
                    %s
                }
            }
            """;

    public static String program(String name, boolean database, String body) {
        String annotation = database ? "Repository" : "FeignClient";
        String type = database ? "OrderRepository" : "PartnerClient";
        return PROGRAM.formatted(name, annotation, annotation, type, type, type, body);
    }

    public static List<String> operations() {
        List<String> cases = new ArrayList<>();
        for (String source : List.of("Arrays.stream(ids)", "items.stream()", "IntStream.rangeClosed(1,5)")) {
            for (String statement : List.of(
                    "SOURCE.map(ACTION).count();", "SOURCE.map(ACTION).sorted().count();",
                    "SOURCE.map(ACTION).filter(v -> true).count();",
                    "SOURCE.filter(v -> true).map(ACTION).count();",
                    "SOURCE.peek(ACTION).mapToLong(v -> v).boxed().count();",
                    "SOURCE.map(ACTION).distinct().count();", "SOURCE.parallel().map(ACTION).count();",
                    "SOURCE.map(ACTION).skip(1).limit(2).count();",
                    "SOURCE.map(ACTION).findFirst();", "SOURCE.map(ACTION).skip(1).findFirst();",
                    "SOURCE.filter(v -> v > 1).map(ACTION).findFirst();",
                    "SOURCE.map(ACTION).filter(v -> v > 2).findFirst();",
                    "SOURCE.map(ACTION).sorted().findAny();", "SOURCE.sorted().map(ACTION).findAny();",
                    "SOURCE.map(ACTION).limit(0).toArray();", "SOURCE.map(ACTION).sorted().limit(0).toArray();",
                    "for (int id : ids) { SOURCE.map(ACTION).findFirst(); }",
                    "for (int id : ids) { SOURCE.map(ACTION).count(); }",
                    "SOURCE.map(k -> Arrays.stream(ids).map(ACTION).sum()).count();",
                    "SOURCE.map(k -> Arrays.stream(ids).map(ACTION).sum()).findFirst();")) {
                cases.add(statement.replace("SOURCE", source));
            }
        }
        cases.add("Arrays.stream(ids).map(ACTION).limit(1).sum();");
        cases.add("Arrays.stream(ids).map(ACTION).filter(v -> v == 5).limit(1).sum();");
        cases.add("IntStream start = Arrays.stream(ids); IntStream part = start.map(ACTION); part.count();");
        cases.add("IntStream part = Arrays.stream(ids).map(ACTION); IntStream alias = part; alias.toArray();");
        cases.add("IntStream part = Arrays.stream(ids).map(ACTION); IntStream alias = part; alias.findFirst();");
        cases.add("IntStream part = Arrays.stream(ids).map(ACTION); part.filter(v -> v > 1).count();");
        return cases;
    }

    @Test
    public void invocationCountSeparatesSkippedWritesFromRepeatedOperations(@TempDir Path temp) throws Exception {
        Map<String, String> examples = new LinkedHashMap<>();
        for (boolean database : List.of(true, false)) {
            for (String operation : operations()) {
                for (String action : List.of("gateway::save", "item -> gateway.save(item)")) {
                    String name = (database ? "Database" : "Remote") + examples.size();
                    String code = program(name, database, operation.replace("ACTION", action));
                    examples.put("probes/" + name + ".java", code);
                }
            }
        }
        List<String> differences = new ArrayList<>();
        try (URLClassLoader compiled = RuntimeSamples.compile(temp, examples)) {
            for (Map.Entry<String, String> item : examples.entrySet()) {
                String type = item.getKey().replace(".java", "").replace('/', '.');
                String source = item.getValue();
                boolean database = type.contains("Database");
                int calls = (int) compiled.loadClass(type).getMethod("run").invoke(null);
                Rule rule = database ? new RepositoryCallInLoopRule() : new HttpCallInLoopRule();
                int repeated = RuleTests.check(rule, source).size();
                int skipped = RuleTests.check(new SkippedStreamWriteRule(), source).size();
                boolean skippedWrite = database && calls == 0 && !source.contains(".peek(");
                if (repeated != (calls > 1 ? 1 : 0) || skipped != (skippedWrite ? 1 : 0)) {
                    differences.add(type + " calls=" + calls + " repeated=" + repeated + " skipped=" + skipped
                            + " " + source.lines().filter(line -> line.contains("gateway.") || line.contains("gateway::"))
                            .findFirst().orElse(""));
                }
            }
        }
        assertThat(differences).isEmpty();
    }

    @Test
    public void versionAndUncertainSourcesDoNotHideARealLoop() {
        String counted = program("Count", true, "items.stream().map(gateway::save).count();");
        assertThat(RuleTests.check(new RepositoryCallInLoopRule(8), counted)).hasSize(1);
        assertThat(RuleTests.check(new SkippedStreamWriteRule(8), counted)).isEmpty();
        assertThat(RuleTests.check(new RepositoryCallInLoopRule(21), counted)).isEmpty();
        assertThat(RuleTests.check(new SkippedStreamWriteRule(21), counted)).hasSize(1);
        for (String body : List.of("IntStream.generate(() -> 1).limit(5).map(gateway::save).count();",
                "items.parallelStream().map(gateway::save).findFirst();",
                "items.parallelStream().map(gateway::save).sorted().count();",
                "items.stream().map(gateway::save).flatMap(Stream::of).count();",
                "IntStream stream = Arrays.stream(ids).map(gateway::save); use(stream); stream.count();")) {
            String code = program("Unknown", true, body);
            assertThat(RuleTests.check(new RepositoryCallInLoopRule(), code)).as(body).hasSize(1);
            assertThat(RuleTests.check(new SkippedStreamWriteRule(), code)).as(body).isEmpty();
        }
    }

    @Test
    public void onlyExternalEffectsAreExplained() {
        String source = """
                import java.util.*;
                class Batch {
                    public static int track(List<Integer> sink, int id) {
                        sink.add(id);
                        return id;
                    }
                    public static void run(List<Integer> entries, List<Integer> sink) {
                        entries.stream().map(i -> track(sink, i)).count();
                        entries.stream().map(i -> i * 2).count();
                        entries.stream().map(i -> { List<Integer> tmp = new ArrayList<>(); tmp.add(i); return tmp; }).count();
                        entries.stream().map(i -> track(sink, i)).distinct().count();
                        entries.stream().peek(sink::add).count();
                    }
                }
                """;
        SkippedStreamWriteRule rule = new SkippedStreamWriteRule();
        assertThat(RuleTests.check(rule, source)).singleElement().satisfies(hit -> {
            assertThat(hit.line()).isEqualTo(8);
            assertThat(hit.steps()).isEmpty();
        });
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        assertThat(RuleTests.check(rule, source)).singleElement()
                .satisfies(hit -> assertThat(hit.steps()).extracting(Violation.Step::line).containsExactly(8, 4, 8));
    }

    @Test
    public void emptyInputDoesNotImplySkippedWriteByTerminal() {
        for (String operation : List.of("items.forEach(gateway::save);", "items.stream().map(gateway::save).toList();",
                "items.stream().map(gateway::save).count();")) {
            String code = program("Masked", true, "if(items.isEmpty()){" + operation + "}");
            assertThat(RuleTests.check(new SkippedStreamWriteRule(), code)).as(operation).isEmpty();
            assertThat(RuleTests.check(new RepositoryCallInLoopRule(), code)).as(operation).isEmpty();
        }
        String count = program("Concrete", true, "if(items.size()==1){items.stream().map(gateway::save).count();}");
        assertThat(RuleTests.check(new SkippedStreamWriteRule(), count)).hasSize(1);
    }
}

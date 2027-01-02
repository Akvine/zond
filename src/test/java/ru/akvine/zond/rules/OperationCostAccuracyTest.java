package ru.akvine.zond.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;
import ru.akvine.zond.rules.performance.ListContainsInLoopRule;
import ru.akvine.zond.rules.performance.MissingBatchProcessingRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;
import ru.akvine.zond.rules.performance.StreamInLoopRule;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/** Сопоставляет статический вывод с независимыми счётчиками вызовов на JDK 21. */
public class OperationCostAccuracyTest {
    private static final Path INPUT = Path.of("src/test/resources/accuracy/operations");

    public record Measurement(String group, int size, long count) {
        public boolean excessive() {
            return group.equals("lookup") ? count >= (long) size * size : count > 1;
        }
    }

    @TestFactory
    public List<DynamicTest> agreesWithObservedWork(@TempDir Path temp) throws Exception {
        Map<String, List<Measurement>> counts = measure(temp);
        Map<String, Set<String>> detected = new HashMap<>();
        detected.put("lookup", methods("Lookups", new ListContainsInLoopRule(), new StreamInLoopRule()));
        detected.put("transport", methods("Transport", new HttpCallInLoopRule(21)));
        detected.put("jdbc", methods("Writes", new RepositoryCallInLoopRule(21), new MissingBatchProcessingRule(21)));
        assertThat(counts).hasSize(43);
        List<DynamicTest> tests = new ArrayList<>();
        counts.forEach((name, samples) -> tests.add(dynamicTest(name, () -> {
            String group = samples.getFirst().group();
            assertThat(samples).hasSize(group.equals("lookup") ? 3 : 1);
            boolean expensive = samples.stream().allMatch(Measurement::excessive);
            assertThat(detected.get(group).contains(name)).as("%s %s", name, samples).isEqualTo(expensive);
        })));
        return tests;
    }

    public Set<String> methods(String type, Rule... rules) throws IOException {
        Path input = INPUT.resolve(type + ".java");
        SourceFile source = RuleTests.parse(input.getFileName(), Files.readString(input));
        Set<String> detected = new HashSet<>();
        List<MethodDeclaration> methods = source.unit().findAll(MethodDeclaration.class);
        for (Rule rule : rules) {
            for (Violation finding : rule.check(source)) {
                for (MethodDeclaration method : methods) {
                    if (method.getBegin().orElseThrow().line <= finding.line()
                            && finding.line() <= method.getEnd().orElseThrow().line) {
                        detected.add(method.getNameAsString());
                    }
                }
            }
        }
        return detected;
    }

    public Map<String, List<Measurement>> measure(Path temp) throws Exception {
        List<String> options = new ArrayList<>(List.of("--release", "21", "-proc:none", "-encoding", "UTF-8",
                "-d", temp.toString()));
        for (String file : List.of("OperationCounts", "Lookups", "Writes", "Transport")) {
            options.add(INPUT.resolve(file + ".java").toString());
        }
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, options.toArray(String[]::new))).isZero();
        // Свой URLStreamHandlerFactory действует только в дочерней JVM. HTTP и JDBC заменены счётчиками.
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Path output = temp.resolve("measurements.csv");
        Process process = new ProcessBuilder(java.toString(), "-Xmx128m", "-XX:ActiveProcessorCount=2",
                "-cp", temp.toString(), "OperationCounts").directory(temp.toFile())
                .redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            assertThat(process.waitFor(40, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        Map<String, List<Measurement>> results = new LinkedHashMap<>();
        for (String line : Files.readAllLines(output)) {
            if (!line.startsWith("group,")) {
                String[] columns = line.split(",");
                results.computeIfAbsent(columns[1], ignored -> new ArrayList<>())
                        .add(new Measurement(columns[0], Integer.parseInt(columns[2]), Long.parseLong(columns[3])));
            }
        }
        return results;
    }
}

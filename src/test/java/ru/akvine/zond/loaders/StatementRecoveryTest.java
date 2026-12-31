package ru.akvine.zond.loaders;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.stmt.UnparsableStmt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import ru.akvine.zond.models.AnalysisCoverage;
import ru.akvine.zond.models.IncompleteMethod;
import ru.akvine.zond.models.LoadResult;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.UnusedCodeRule;
import ru.akvine.zond.rules.codesmell.UnusedLocalVariableRule;
import ru.akvine.zond.rules.support.CallerGuards;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class StatementRecoveryTest {
    @TempDir
    private Path root;

    @Test
    public void preservesACompleteNeighbourAndReportsTheOriginalLocation() throws IOException {
        for (String end : List.of("\n", "\r\n")) {
            for (boolean incremental : List.of(true, false)) {
                String body = String.join(end, "import java.util.List;", "public class Job {",
                        "    public void run(List<String> strings) {",
                        "        for (String item : strings) {",
                        "            boolean started = true;",
                        "            for (String.)",
                        "        }",
                        "    }",
                        "    public int next() {",
                        "        int discarded = 42;",
                        "        return 2;",
                        "    }",
                        "}");
                Path file = Files.writeString(root.resolve("Job.java"), body);
                FileSystemSourceLoader loader = new FileSystemSourceLoader();
                ReflectionTestUtils.setField(loader, "incremental", incremental);
                for (int pass = 0; pass < 2; pass++) {
                    LoadResult result = loader.load(file);
                    assertThat(result.failedFiles()).isEmpty();
                    assertThat(result.diagnostics()).singleElement().satisfies(issue -> {
                        assertThat(issue.recovered()).isTrue();
                        assertThat(issue.line()).isEqualTo(6);
                        assertThat(issue.column()).isEqualTo(24);
                        assertThat(issue.message()).contains("3–8").doesNotContain("started", "strings");
                    });
                    SourceFile source = result.sources().getFirst();
                    assertThat(source.nodesOf(UnparsableStmt.class)).hasSize(1);
                    assertThat(source.nodesOf(MethodDeclaration.class)).hasSize(2);
                    assertThat(source.unit().getStorage().orElseThrow().getPath()).isEqualTo(file);
                    assertThat(new UnusedLocalVariableRule().check(source)).extracting(Violation::line).containsExactly(10);
                    AnalysisCoverage coverage = new AnalysisCoverage();
                    coverage.inputs(result, List.of());
                    assertThat(coverage.partial()).isTrue();
                    assertThat(coverage.limited(file, 3)).isTrue();
                    assertThat(coverage.limited(file, 7)).isTrue();
                    assertThat(coverage.limited(file, 10)).isFalse();
                }
                assertThat(Files.readString(file)).isEqualTo(body);
                assertThat(loader.cacheHits()).isZero();
            }
        }
    }

    @Test
    public void doesNotInferAnUnusedMemberOrAllSafeInputsFromAnIncompleteReturn() throws IOException {
        Path file = root.resolve("Batch.java");
        String text = """
                import java.util.List;
                public class Batch {
                    private final String raw = "private-marker";
                    public int run(List<String> inputs) {
                        return inputs.stream().map(text -> decode(raw)).findFirst().orElse(0)
                    }
                    private static int decode(String text) { return Integer.parseInt(text); }
                    public int ok() { return decode("21"); }
                    private static int forgotten() { return 1; }
                }
                """;
        Files.writeString(file, text);
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        LoadResult result = loader.load(file);
        assertThat(result.diagnostics()).singleElement().satisfies(issue -> {
            assertThat(issue.recovered()).isTrue();
            assertThat(issue.line()).isEqualTo(6);
            assertThat(issue.message()).doesNotContain("private-marker", "decode", "raw");
        });
        SourceFile source = result.sources().getFirst();
        assertThat(IncompleteMethod.of(source.unit()).mentions("decode")).isTrue();
        assertThat(IncompleteMethod.of(source.unit()).mentions("raw")).isTrue();
        MethodDeclaration decoder = source.unit().getType(0).getMethodsByName("decode").getFirst();
        assertThat(new CallerGuards(result.sources()).callsTo(decoder)).isEmpty();
        assertThat(new UnusedCodeRule().check(source)).extracting(Violation::line).containsExactly(9);
        Files.writeString(file, text.replace(".orElse(0)", ".orElse(0);"));
        LoadResult repaired = loader.load(file);
        assertThat(repaired.diagnostics()).isEmpty();
        assertThat(IncompleteMethod.of(repaired.sources().getFirst().unit()).present()).isFalse();
        assertThat(loader.cacheHits()).isZero();
    }

    @Test
    public void refusesGlobalDamageOrMultipleUnknownStatements() throws IOException {
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        Path file = root.resolve("Interrupted.java");
        for (String declaration : List.of("private int member = ;", "public void bad() { int x = ; int y = ; }",
                "public void bad() { int x = 1;", "public void bad( { }", "public void bad() { /*")) {
            Files.writeString(file, "class Interrupted { public void ok() {} " + declaration + " }");
            LoadResult failed = loader.load(file);
            assertThat(failed.failedFiles()).as(declaration).containsExactly(file);
            assertThat(failed.sources()).isEmpty();
        }
    }
}

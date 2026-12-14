package ru.akvine.zond.rules.flow;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Nodes;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.SmtBackend.Verdict;

public class TheoryRefinementPrecisionTest {
    private static final SmtOptions OPTIONS = new SmtOptions(true, 2000, 20, true, true, true);
    private static final String METHOD = """
            public int example(int x) {
                int[] cells = new int[2];
                cells[1] = 9;
                int index = 1;
                if (x == 0) { index = 0; }
                %s
                return 100 / cells[index];
            }
            """;

    public Verdict verdict(TheoryProbe probe, String source) {
        MethodDeclaration method = StaticJavaParser.parseMethodDeclaration(source);
        BinaryExpr division = method.findFirst(BinaryExpr.class,
                binary -> binary.getOperator() == BinaryExpr.Operator.DIVIDE).orElseThrow();
        return probe.violation(method, division, false);
    }

    @Test
    public void spuriousSafeAndUnsafeModelsTriggerRefinementButRealAlternativesSurvive() {
        try (Z3Backend backend = new Z3Backend(OPTIONS)) {
            TheoryProbe bad = backend.probe();
            assertThat(verdict(bad, METHOD.formatted("if (x != 0) { return 7; }"))).isEqualTo(Verdict.ALWAYS);
            assertThat(bad.refinements()).isPositive();
            TheoryProbe safe = backend.probe();
            assertThat(verdict(safe, METHOD.formatted("if (x == 0) { return 7; }"))).isEqualTo(Verdict.NEVER);
            assertThat(safe.refinements()).isPositive();
            assertThat(verdict(backend.probe(), METHOD.formatted(""))).isEqualTo(Verdict.UNKNOWN);
        }
    }

    @Test
    public void unexecutedArrayReadDoesNotMakeTheOtherBranchUnreachable() {
        String method = """
                public int guarded(int x) {
                    int[] values = new int[1];
                    int result;
                    if (x < 0) { result = values[x]; } else { result = 0; }
                    return 20 / result;
                }
                """;
        try (Z3Backend backend = new Z3Backend(OPTIONS)) {
            assertThat(verdict(backend.probe(), method)).isEqualTo(Verdict.ALWAYS);
            assertThat(verdict(backend.probe(), method.replace("result = 0", "result = 8"))).isEqualTo(Verdict.NEVER);
            assertThat(verdict(backend.probe(), method.replace("result = 0", "result = values[-1]")))
                    .isEqualTo(Verdict.UNKNOWN);
        }
    }

    @Test
    public void refinedProofReachesScannerOnlyForTheFailingPath(@TempDir Path root) throws IOException {
        String bad = METHOD.formatted("if (x != 0) { return 7; }");
        String safe = METHOD.formatted("if (x == 0) { return 7; }").replace("example", "safe");
        String mixed = METHOD.formatted("").replace("example", "mixed");
        Files.writeString(root.resolve("Cases.java"), "public class Cases {" + bad + safe + mixed + "}");
        List<SourceFile> sources = new FileSystemSourceLoader().load(root, p -> true, List.of(), 1).sources();
        List<FlowAnalysis.Located> errors = FlowAnalysis.of(sources, OPTIONS)
                .findings(Set.of(FlowAnalysis.Kind.DIVISION_BY_ZERO));
        assertThat(errors).extracting(error -> Nodes.enclosingCallable(error.finding().node())
                        .map(MethodDeclaration.class::cast).orElseThrow().getNameAsString())
                .containsExactly("example");
    }
}

package ru.akvine.zond.rules.flow;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.MethodStore;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.flow.FlowAnalysis.Kind;
import ru.akvine.zond.rules.flow.FlowAnalysis.Located;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;
import ru.akvine.zond.rules.logical.DivisionByZeroRule;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.DIVISION_BY_ZERO;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.NULL_DEREFERENCE;

public class FlowReportTest {
    private static final Set<Kind> BOTH = Set.of(DIVISION_BY_ZERO, NULL_DEREFERENCE);
    private static final Set<Kind> DIVISION = Set.of(DIVISION_BY_ZERO);
    private static final SmtOptions NO_SOLVER = new SmtOptions(false, 100, 0, false, false, false);

    @Test
    public void scannerAndStandaloneRulesPreserveFindingsAndOrder() {
        List<SourceFile> files = module();
        FlowAnalysis direct = FlowAnalysis.forRules(files, SmtOptions.DEFAULT, BOTH);
        List<Located> expected = direct.findings(BOTH);
        assertThat(expected).extracting(item -> item.finding().kind())
                .containsExactly(DIVISION_BY_ZERO, NULL_DEREFERENCE, DIVISION_BY_ZERO);
        assertThat(report(files, BOTH).getFirst()).isSameAs(expected.getFirst());
        List<Violation> division = new DivisionByZeroRule().checkProject(files, BOTH);
        List<Violation> dereference = new AlwaysNullDereferenceRule().checkProject(files, BOTH);

        AnalysisRun scan = startScan(files);
        assertThat(report(files, BOTH)).containsExactlyElementsOf(expected);
        assertThat(new DivisionByZeroRule().checkProject(files, BOTH)).hasSize(2).isEqualTo(division);
        assertThat(new AlwaysNullDereferenceRule().checkProject(files, BOTH)).hasSize(1).isEqualTo(dereference);
        assertThat(scan.partial()).isFalse();
    }

    @Test
    public void parallelRulesShareOneComputationAndFilterOnlyTheirOwnKinds() throws Exception {
        List<SourceFile> files = module();
        startScan(files);
        List<Future<List<Located>>> reports = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            for (int index = 0; index < 24; index++) {
                Set<Kind> selected = index % 2 == 0 ? BOTH : DIVISION;
                reports.add(pool.submit(() -> report(files, selected)));
            }
        }
        List<Located> all = reports.getFirst().get();
        assertThat(all).hasSize(3);
        for (int index = 0; index < reports.size(); index++) {
            List<Located> current = reports.get(index).get();
            assertThat(current).hasSize(index % 2 == 0 ? 3 : 2);
            assertThat(current.getFirst()).isSameAs(all.getFirst());
            assertThat(current.getLast()).isSameAs(all.getLast());
        }
    }

    @Test
    public void isolatesModulesRunsRequestedKindsAndSolverOptions() {
        List<SourceFile> files = module();
        startScan(files);
        Located first = report(files, DIVISION).getFirst();
        assertThat(report(new ArrayList<>(files), DIVISION).getFirst()).isNotSameAs(first);
        assertThat(FlowAnalysis.findingsForRules(files, NO_SOLVER, BOTH, DIVISION).findFirst().orElseThrow())
                .isNotSameAs(first);
        assertThat(FlowAnalysis.findingsForRules(files, SmtOptions.DEFAULT, DIVISION, BOTH))
                .extracting(item -> item.finding().kind())
                .containsExactly(DIVISION_BY_ZERO, DIVISION_BY_ZERO);
        assertThat(report(files, DIVISION).getFirst()).isSameAs(first);
        startScan(files);
        assertThat(report(files, DIVISION).getFirst()).isNotSameAs(first);
        assertThat(report(List.of(), BOTH)).isEmpty();
    }

    private List<Located> report(List<SourceFile> files, Set<Kind> selected) {
        return FlowAnalysis.findingsForRules(files, SmtOptions.DEFAULT, BOTH, selected).toList();
    }

    private AnalysisRun startScan(List<SourceFile> files) {
        return new AnalysisRun(files, new MethodStore(Path.of("."), null, 64), 64, false);
    }

    private List<SourceFile> module() {
        CompilationUnit unit = StaticJavaParser.parse("""
                class Sample {
                    int divide(int x) { int zero = 0; return x / zero; }
                    int length() { String text = null; return text.length(); }
                    int divideAgain(int x) { int zero = 0; return x / zero; }
                }
                """);
        return List.of(new SourceFile(Path.of("Sample.java"), unit));
    }
}

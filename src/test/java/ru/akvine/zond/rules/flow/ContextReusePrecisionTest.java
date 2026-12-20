package ru.akvine.zond.rules.flow;

import com.github.javaparser.StaticJavaParser;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.MethodStore;
import ru.akvine.zond.models.SourceFile;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.DIVISION_BY_ZERO;

public class ContextReusePrecisionTest {
    @Test
    public void equalInputsThroughDifferentDelegatesShareTheSameCompletedSummary() {
        StringBuilder code = new StringBuilder("""
                class Service {
                    int offset(int n) { return n - 14; }
                    int first(int n) { return offset(n); }
                    int second(int n) { return first(n); }
                """);
        for (int i = 1; i <= 14; i++) {
            code.append("int run").append(i).append("() { offset(").append(i).append("); first(")
                    .append(i).append("); return 10 / second(").append(i).append("); }\n");
        }
        Result result = inspect(code + "}");
        assertThat(result.analysis().partial()).isFalse();
        assertThat(result.divisions()).containsExactly(18);
    }

    @Test
    public void interruptedCalleeCanBeReevaluatedFromAShallowerCaller() {
        StringBuilder code = new StringBuilder("class Service {\nint deep() { return call0(1); }\n");
        for (int i = 0; i < 19; i++) {
            code.append("int call").append(i).append("(int n) { return call").append(i + 1).append("(n); }\n");
        }
        Result result = inspect(code + """
                    int call19(int n) { return n - 1; }
                    int shallow() { return 12 / call14(1); }
                    int safe() { return 12 / call14(2); }
                }
                """);
        assertThat(result.analysis().coverage().summary()).anyMatch(line -> line.contains("Глубина межпроцедурного анализа"));
        assertThat(result.divisions()).containsExactly(23);
    }

    @Test
    public void smallLeavesReuseExactResultsWithinTheSharedBudget() {
        StringBuilder code = new StringBuilder("class Service { int offset(int n) { return n - 26; }\n");
        for (int i = 1; i <= 28; i++) {
            code.append("int run").append(i).append("() { return 12 / offset(").append(i).append("); }\n");
        }
        Result result = inspect(code + "}");
        assertThat(result.analysis().partial()).isFalse();
        assertThat(result.analysis().summary()).anyMatch(line -> line.contains("Контексты из общего бюджета для конечных методов · 4"));
        assertThat(result.divisions()).containsExactly(27);
    }

    @Test
    public void genuineContextLimitIsStillReportedForMethodsWithNestedCalls() {
        StringBuilder code = new StringBuilder(
                "class Service { int square(int n) { return multiply(n,n); } int multiply(int x,int y) { return x*y; }\n");
        for (int i = 1; i <= 26; i++) {
            code.append("int run").append(i).append("() { return square(").append(i).append("); }\n");
        }
        Result result = inspect(code + "}");
        assertThat(result.analysis().coverage().summary()).anyMatch(line -> line.contains("Лимит контекстов вызова"));
    }

    @Test
    public void sharedSpaceIsBoundedEvenForTinyLeaves() {
        StringBuilder code = new StringBuilder("class Service { int square(int n) { return n * n; }\n");
        for (int i = 0; i < 65; i++) {
            code.append("int run").append(i).append("() { return square(").append(i).append("); }\n");
        }
        Result result = inspect(code + "}", 1);
        assertThat(result.analysis().summary()).anyMatch(line -> line.contains("Контексты из общего бюджета для конечных методов · 32"));
        assertThat(result.analysis().coverage().summary()).anyMatch(line -> line.contains("Лимит контекстов вызова"));
    }

    private Result inspect(String code) {
        return inspect(code, 64);
    }

    private Result inspect(String code, int memoryMb) {
        SourceFile source = new SourceFile(Path.of("Service.java"), StaticJavaParser.parse(code));
        List<SourceFile> files = List.of(source);
        AnalysisRun run = new AnalysisRun(files, new MethodStore(Path.of("."), null, 64), memoryMb);
        List<Integer> lines = FlowAnalysis.of(files).findings(Set.of(DIVISION_BY_ZERO)).stream()
                .map(item -> item.finding().node().getBegin().orElseThrow().line)
                .toList();
        return new Result(run, lines);
    }

    public record Result(AnalysisRun analysis, List<Integer> divisions) {}
}

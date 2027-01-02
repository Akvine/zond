package ru.akvine.zond.models;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.MethodDeclaration;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class AnalysisStatisticsTest {
    @Test
    public void visitsAreUniqueByFileLineAndColumnAcrossParallelRequests() {
        SourceFile normal = file("src/main/java/Example.java");
        SourceFile test = file("src/test/java/Fixture.java");
        List<SourceFile> files = List.of(normal, test);
        AnalysisStatistics statistics = new AnalysisStatistics(files);
        List<MethodDeclaration> declarations = normal.nodesOf(MethodDeclaration.class);
        List<MethodDeclaration> methods = List.of(declarations.getFirst(), declarations.getLast(),
                test.nodesOf(MethodDeclaration.class).getLast(), declarations.getFirst());
        methods.parallelStream().forEach(method -> {
            statistics.visit(method);
            statistics.limit(method, "Лимит");
        });
        String first = statistics.location(declarations.getFirst());
        String second = statistics.location(declarations.getLast());
        assertThat(first).startsWith(normal.path().toString()).isNotEqualTo(second);
        assertThat(statistics.summary()).containsExactly(
                "Объявлений методов и конструкторов 4, посещено анализом потока данных 3",
                "Посещено объявлений в основных исходниках 2 из 2, в тестовых исходниках 1 из 2",
                "Лимит · 3 (" + first + ", " + second + ", " + statistics.location(methods.get(2)) + ")");
    }

    @Test
    public void configuredTestRootsAreUsedWhenTheirPathDoesNotFollowTheBuildConvention() {
        SourceFile tests = file("sandbox/Fixture.java");
        SourceFile main = file("test/root/Example.java");
        List<SourceFile> files = List.of(main, tests);
        AnalysisRun analysis = new AnalysisRun(files, null, 0, true, source -> source == tests);
        AnalysisRun.visit(main.nodesOf(MethodDeclaration.class).getFirst());
        assertThat(analysis.summary()).contains("Посещено объявлений в основных исходниках 1 из 2, в тестовых исходниках 0 из 2");
        AnalysisRun disabled = new AnalysisRun(files, null, 0, false, source -> {
            throw new AssertionError("Отключённая статистика не запрашивает набор исходников");
        });
        assertThat(disabled.summary()).isEmpty();
    }

    public SourceFile file(String name) {
        return new SourceFile(Path.of(name), StaticJavaParser.parse(
                "class Example { public void create() {} public void change() {} }"));
    }
}

package ru.akvine.zond.models;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class PartialJavaCoveragePrecisionTest {
    @Test
    public void recoveryLimitsOnlyTheAffectedLineAndKeepsTheScanPartial() {
        Path file = Path.of("Example.java");
        JavaParseDiagnostic recovered = new JavaParseDiagnostic(file, 28, 25, "Недопустимый символ", true);
        AnalysisCoverage coverage = new AnalysisCoverage();
        coverage.inputs(new LoadResult(List.of(), List.of(), List.of(), List.of(), List.of(recovered)), List.of());
        assertThat(coverage.partial()).isTrue();
        assertThat(coverage.missingInputs()).isTrue();
        assertThat(coverage.limited(file, 28)).isTrue();
        assertThat(coverage.limited(file, 29)).isFalse();
        assertThat(coverage.limited(Path.of("Other.java"), 28)).isFalse();
        assertThat(coverage.summary()).containsExactly(
                "Частично восстановлен синтаксис Java · Example.java:28:25 — Недопустимый символ");
    }

    @Test
    public void missingBuildModelsAffectCoverageEvenWhenAllDirectJarsWereFound() {
        AnalysisCoverage coverage = new AnalysisCoverage();
        coverage.libraries(new ModuleClasspath(Map.of(), List.of("parent corp:parent:3", "BOM corp:platform:1")));
        assertThat(coverage.missingInputs()).isTrue();
        assertThat(coverage.partial()).isTrue();
        assertThat(coverage.summary()).singleElement().asString().contains("BOM corp:platform:1", "parent corp:parent:3");
        assertThat(coverage.dependencyDetails()).isEmpty();
    }

    @Test
    public void detailedOutputIncludesMissingCoordinatesBeyondTheSampleOnlyOnce() {
        AnalysisCoverage coverage = new AnalysisCoverage();
        coverage.inputs(new LoadResult(List.of(), List.of()), List.of("d", "g", "c", "a", "b", "e", "f", "g"));
        assertThat(coverage.summary()).containsExactly("Недоступные зависимости · 7 (a, b, c, d, e)");
        assertThat(coverage.dependencyDetails()).containsExactly(
                "Недоступная зависимость · f", "Недоступная зависимость · g");
    }
}

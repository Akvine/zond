package ru.akvine.zond.rules.quality;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.services.ConfidenceCalibration.Label;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class AccuracyGateTest {
    private static final String HASH = "a".repeat(64);
    private static final ScanPerformance BEFORE = new ScanPerformance(2_000_000_000L, 3_000_000_000L,
            500_000_000L, 200_000_000L);

    @TempDir
    public Path folder;

    public AccuracySnapshot snapshot(ScanPerformance resources, Label a, Label b, Label c, Label d) {
        return new AccuracySnapshot(HASH, "jdk", resources, Map.of("a", a, "b", b, "c", c, "d", d));
    }

    @Test
    public void equalOverallPrecisionDoesNotExcuseRegressionsOnIndividualSamples() throws IOException {
        AccuracySnapshot base = snapshot(BEFORE, Label.TP, Label.FN, Label.FP, Label.TN);
        Path path = folder.resolve("reference.tsv");
        base.write(path);
        assertThat(AccuracySnapshot.read(path)).isEqualTo(base);
        AccuracySnapshot swapped = snapshot(BEFORE, Label.FN, Label.TP, Label.TN, Label.FP);
        assertThat(swapped.regressions(base)).containsExactly("a · TP → FN", "d · TN → FP");
        assertThat(snapshot(BEFORE, Label.TP, Label.TP, Label.TN, Label.TN).regressions(base)).isEmpty();
        assertThat(base.regressions(null)).hasSize(2);
    }

    @Test
    public void comparesEachResourceAndIgnoresSmallMeasurementNoise() {
        ScanPerformance slower = new ScanPerformance(3_000_000_000L, 4_000_000_000L, 600_000_000L, 250_000_000L);
        ScanPerformance noise = new ScanPerformance(2_050_000_000L, 3_040_000_000L, 502_000_000L, 208_000_000L);
        assertThat(slower.regressions(BEFORE)).hasSize(4);
        assertThat(noise.regressions(BEFORE)).isEmpty();
        assertThat(ScanPerformance.median(List.of(slower, BEFORE, noise))).isEqualTo(noise);
        assertThatThrownBy(() -> ScanPerformance.median(List.of(noise, slower))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void cannotReuseReferenceForChangedDataOrAnIncompatibleEnvironment() throws IOException {
        AccuracySnapshot base = snapshot(BEFORE, Label.TP, Label.FN, Label.TN, Label.TN);
        assertThatThrownBy(() -> base.regressions(new AccuracySnapshot(HASH, "other", BEFORE, base.results())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> base.regressions(new AccuracySnapshot("b".repeat(64), "jdk", BEFORE, base.results())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> base.regressions(snapshot(BEFORE, Label.TN, Label.FN, Label.TN, Label.TN)))
                .isInstanceOf(IllegalArgumentException.class);
        Path path = folder.resolve("corrupt.tsv");
        base.write(path);
        Files.writeString(path, Files.readString(path) + "a\tTP\n");
        assertThatThrownBy(() -> AccuracySnapshot.read(path)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void corpusPinsSourceAndLabelsAndRejectsDuplicateVerdictsOrOutsidePaths() throws IOException {
        Path source = Files.createDirectory(folder.resolve("source"));
        Path program = Files.writeString(source.resolve("Rule.java"), "class Rule {}");
        String label = "case1\tcause\tRule.java\tjr:105\t0\t0\n";
        String lines = AccuracyCorpus.HEADER + "\n" + label;
        Path file = Files.writeString(folder.resolve("cases.tsv"), lines);
        String digest = AccuracyCorpus.load(folder).digest();
        Files.writeString(program, "class Rule { public void run() {} }");
        assertThat(AccuracyCorpus.load(folder).digest()).isNotEqualTo(digest);
        Files.writeString(file, lines + label.replace("case1", "case2"));
        assertThatThrownBy(() -> AccuracyCorpus.load(folder)).isInstanceOf(IllegalArgumentException.class);
        Files.writeString(file, lines.replace("Rule.java", "../cases.tsv"));
        assertThatThrownBy(() -> AccuracyCorpus.load(folder)).isInstanceOf(IllegalArgumentException.class);
        Files.writeString(file, lines.replace("jr:105", "jr:900000000"));
        assertThatThrownBy(() -> AccuracyCorpus.load(folder).rules()).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void runtimeCountsMustUnambiguouslyLabelTheOperation() {
        assertThat(new RuntimeLabels.Sample(19, 361).positive("lookup")).isTrue();
        assertThat(new RuntimeLabels.Sample(19, 1).positive("jdbc")).isFalse();
        assertThatThrownBy(() -> new RuntimeLabels.Sample(19, 2).positive("transport"))
                .isInstanceOf(IllegalStateException.class);
    }
}

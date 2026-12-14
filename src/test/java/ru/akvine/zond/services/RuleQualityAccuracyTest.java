package ru.akvine.zond.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.RuleTiming;
import ru.akvine.zond.models.ScanInsights;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;

public class RuleQualityAccuracyTest {
    @TempDir
    public Path root;

    @Test
    public void requestedDashboardSeparatesMeasuredAndUnlabelledRules() throws IOException {
        Path dashboard = root.resolve("reports/quality.html");
        Path labels = Files.writeString(root.resolve("reviews.tsv"),
                "a\tjr:105\tPROBABLE\tTP\nb\tjr:105\tPROBABLE\tFP\nc\tjr:105\t-\tFN\n");
        Files.copy(Path.of("src/test/java/accuracy/NextCases.java"), root.resolve("NextCases.java"));
        Scanner scanner = ExecutionAccuracyTest.scanner();
        assertThat(scanner.scan(root).timings()).allMatch(timing -> timing.allocatedBytes() == -1);
        assertThat(dashboard).doesNotExist();
        setField(scanner, "quality", dashboard.toString());
        setField(scanner, "labels", labels.toString());
        ScanResult result = scanner.scan(root, ScanOptions.defaults().withThreads(2));
        assertThat(result.timings()).hasSize(2).allMatch(timing -> timing.nanos() > 0);
        if (java.lang.management.ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean bean
                && bean.isThreadAllocatedMemorySupported() && bean.isThreadAllocatedMemoryEnabled()) {
            assertThat(result.timings()).allMatch(timing -> timing.allocatedBytes() > 0);
        }
        assertThat(Files.readString(dashboard)).contains("jr:63", "jr:105", "50.0%", "1 / 1 / 1 / 0",
                "<td>—</td>", "Правил с разметкой<b>1</b>").doesNotContain("{rows}", "repository.findById");
    }

    @Test
    public void reportEscapesNamesAndRefusesAnUnrelatedFile() throws IOException {
        ScanResult scan = new ScanResult(root, 1, 1, 0, List.of(), 0, false, List.of(), 0,
                List.of(new RuleTiming("jr:1", "<test & name>", 7000)), 7000, null,
                new ScanInsights(List.of("missing"), Map.of(), List.of(), true));
        assertThat(RuleQualityReport.render(scan, Map.of())).contains("&lt;test &amp; name&gt;", "Анализ неполный");
        Path wrong = Files.writeString(root.resolve("source.java"), "original");
        assertThatThrownBy(() -> RuleQualityReport.write(wrong, scan, Map.of())).isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.readString(wrong)).isEqualTo("original");
    }
}

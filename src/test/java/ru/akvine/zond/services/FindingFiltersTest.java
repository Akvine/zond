package ru.akvine.zond.services;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.Violation;

public class FindingFiltersTest {
    @Test
    public void suppressedAndOutOfScopeFindingsDoNotInflateLowConfidenceCount(@TempDir Path root)
            throws IOException {
        Path source = root.resolve("Order.java");
        Files.writeString(source, """
                class Order {
                    int hidden; // zond:ignore
                    int uncertain;
                    int first;
                    int last;
                }
                """);
        ScanOptions options = ScanOptions.defaults()
                .withChangedFiles(Set.of(source))
                .withMinConfidence(Confidence.PROBABLE);
        FindingFilters filters = new FindingFilters(options, List.of());
        ScanContext context = new ScanContext(root, List.of(), List.of(), List.of());
        Violation first = issue(source, 4, Confidence.PROBABLE);
        Violation last = issue(source, 5, Confidence.CONFIRMED);
        List<Violation> findings = List.of(
                last,
                issue(root.resolve("Unchanged.java"), 1, Confidence.SUSPICION),
                issue(source, 2, Confidence.SUSPICION),
                issue(source, 3, Confidence.SUSPICION),
                first);

        FindingFilters.Result result = filters.select(findings, context);

        assertThat(result.suppressedCount()).isOne();
        assertThat(result.lowConfidenceCount()).isOne();
        assertThat(result.violations()).containsExactly(first, last);
    }

    @Test
    public void sharedDiagnosticsAreMergedOnlyAcrossModules(@TempDir Path root) {
        FindingFilters filters = new FindingFilters(ScanOptions.defaults(), List.of());
        ScanContext first = new ScanContext(root.resolve("a"), List.of(), List.of(), List.of());
        ScanContext second = new ScanContext(root.resolve("b"), List.of(), List.of(), List.of());
        Violation shared = issue(root.resolve("schema.sql"), 1, Confidence.PROBABLE);
        List<Violation> findings = List.of(shared, shared);

        assertThat(filters.assess(findings, List.of(first, second))).containsExactly(shared);
        assertThat(filters.assess(findings, List.of(first))).containsExactly(shared, shared);
    }

    public Violation issue(Path file, int line, Confidence confidence) {
        return new Violation(ErrorLevel.MAJOR, ErrorType.LOGICAL, "jr:1", "SampleRule", file, line, "message", confidence);
    }

    @Test
    public void repeatedIndexAdviceKeepsVisibleLocationsInOneFileOnly(@TempDir Path root) throws IOException {
        Path source = root.resolve("LedgerDao.java");
        Path other = root.resolve("AnotherDao.java");
        Files.writeString(source, """
                class LedgerDao {
                    int hidden; // zond:ignore
                    int code;
                    int title;
                    int second;
                    int third;
                }
                """);
        Files.writeString(other, "class AnotherDao {}\n");
        ScanOptions options = ScanOptions.defaults().withMinConfidence(Confidence.SUSPICION);
        FindingFilters filters = new FindingFilters(options, List.of());
        ScanContext context = new ScanContext(root, List.of(), List.of(), List.of());
        List<Violation> findings = List.of(index(source, 6, "ledger.code"), index(source, 2, "ledger.code"),
                index(source, 3, "ledger.code"), index(source, 4, "ledger.title"), index(source, 5, "ledger.code"),
                index(other, 1, "ledger.code"));
        FindingFilters.Result selected = filters.select(findings, context);
        assertThat(selected.suppressedCount()).isOne();
        assertThat(selected.violations()).extracting(Violation::line).containsExactly(1, 3, 4);
        Violation grouped = selected.violations().get(1);
        assertThat(grouped.message()).contains("5, 6").doesNotContain("2,");
        assertThat(grouped.evidence().origins()).extracting(origin -> origin.line()).containsExactly(3, 5, 6);
    }

    public Violation index(Path file, int line, String column) {
        return new Violation(ErrorLevel.MAJOR, ErrorType.PERFORMANCE, "jr:391", "QueryWithoutIndexRule",
                file, line, "Проверьте индекс по " + column, Confidence.SUSPICION);
    }
}

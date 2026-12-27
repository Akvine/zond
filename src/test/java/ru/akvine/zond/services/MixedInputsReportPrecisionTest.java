package ru.akvine.zond.services;

import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.FileKind;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.printers.PrinterFactory;
import ru.akvine.zond.printers.ReportFormatter;
import ru.akvine.zond.rules.examples.RuleExample;
import ru.akvine.zond.rules.examples.RuleExamples;
import ru.akvine.zond.rules.logical.CqlPrimaryKeyCountRule;
import ru.akvine.zond.rules.logical.DuplicateJdbcInsertKeyRule;
import ru.akvine.zond.rules.logical.InvalidProtoFieldNumberRule;
import ru.akvine.zond.rules.logical.MissingOpenApiPathParameterRule;
import ru.akvine.zond.rules.logical.MongoEmptyStageBodyRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class MixedInputsReportPrecisionTest {
    private static final Set<Integer> EXAMPLES = Set.of(917, 968, 1185, 1279);
    private static final List<String> EXPECTED = List.of("jr:917", "jr:968", "jr:1134", "jr:1185", "jr:1279");
    private final Scanner scanner = new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
            new FileSystemTextFileLoader(), List.of(new InvalidProtoFieldNumberRule(),
            new MissingOpenApiPathParameterRule(), new MongoEmptyStageBodyRule(),
            new CqlPrimaryKeyCountRule(), new DuplicateJdbcInsertKeyRule()),
            (index, total, rule) -> {}, RuleSettings.empty());

    @Test
    public void writesMixedFindingsToEveryReportFormat(@TempDir Path root) throws IOException {
        Path input = project(root.resolve("app"), true);
        ScanResult result = scanner.scan(input);
        assertThat(result.filesCount()).isEqualTo(6);
        assertThat(result.violations()).extracting(Violation::ruleCode).containsExactlyInAnyOrderElementsOf(EXPECTED);
        PrinterFactory factory = new PrinterFactory(new ReportFormatter());
        for (String extension : List.of("txt", "html", "md", "sarif", "xlsx")) {
            Path report = root.resolve("report." + extension);
            factory.create(report).print(result);
            String content = extension.equals("xlsx") ? worksheet(report) : Files.readString(report);
            for (String code : EXPECTED) {
                assertThat(content).as(extension + " " + code).contains(code);
            }
        }
    }

    @Test
    public void respectsInputFiltersAndDoesNotReuseResultsBetweenProjects(@TempDir Path root) throws IOException {
        ScanOptions sql = ScanOptions.defaults().withSkippedKinds(
                Set.of(FileKind.NOSQL, FileKind.PROTOBUF, FileKind.OPENAPI));
        ScanResult filtered = scanner.scan(project(root.resolve("first"), true), sql);
        assertThat(filtered.filesCount()).isEqualTo(2);
        assertThat(filtered.violations()).extracting(Violation::ruleCode).containsExactly("jr:1279");
        ScanResult corrected = scanner.scan(project(root.resolve("second"), false));
        assertThat(corrected.filesCount()).isEqualTo(6);
        assertThat(corrected.violations()).isEmpty();
    }

    private Path project(Path root, boolean defective) throws IOException {
        for (RuleExample example : RuleExamples.all()) {
            if (EXAMPLES.contains(example.number())) {
                Map<String, String> files = defective ? example.before() : example.after();
                for (Map.Entry<String, String> entry : files.entrySet()) {
                    Path target = root.resolve(entry.getKey()).normalize();
                    assertThat(target.startsWith(root)).isTrue();
                    Files.createDirectories(target.getParent());
                    Files.writeString(target, entry.getValue());
                }
            }
        }
        Files.writeString(root.resolve("src/main/resources/db/records.mongo.js"), defective
                ? "db.entries.aggregate([{$project:{}}]);" : "db.entries.aggregate([{$project:{id:1}}]);");
        return root;
    }

    private String worksheet(Path path) throws IOException {
        try (Workbook workbook = WorkbookFactory.create(path.toFile(), null, true)) {
            StringBuilder output = new StringBuilder();
            workbook.getSheetAt(1).forEach(row -> row.forEach(cell -> output.append(cell).append('\n')));
            return output.toString();
        }
    }
}

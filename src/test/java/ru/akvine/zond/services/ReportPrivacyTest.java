package ru.akvine.zond.services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.models.Violation.Step;
import ru.akvine.zond.printers.FilePrinter;
import ru.akvine.zond.printers.HtmlPrinter;
import ru.akvine.zond.printers.MarkdownPrinter;
import ru.akvine.zond.printers.ReportFormatter;
import ru.akvine.zond.printers.SarifPrinter;
import ru.akvine.zond.printers.XlsxPrinter;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.codesmell.DuplicateStringLiteralRule;
import ru.akvine.zond.rules.support.privacy.PrivateText;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;

public class ReportPrivacyTest {
    private static final String JAVA = "fictionalCase!812";
    private static final String CONFIG = "syntheticFixture!24";
    private static final String HEADER = "OnlyIllustration098";
    private static final String MAIL = "tester.one@fabricated.invalid";
    private static final String PHONE = "+1 (202) 555-0115";
    private static final String CARD = "4111111111111111";
    private static final String DIRECT = "demoSentinel932";
    private static final String[] MARKERS = {JAVA, CONFIG, HEADER, MAIL, PHONE, CARD, DIRECT};

    /** Имитирует стороннюю диагностику, которая вставила фрагмент кода в каждое поле. */
    public static final class EchoRule extends AbstractRule {
        @Override
        public String code() {
            return "jr:9001";
        }

        @Override
        public ErrorLevel errorLevel() {
            return ErrorLevel.MAJOR;
        }

        @Override
        public ErrorType errorType() {
            return ErrorType.LOGICAL;
        }

        @Override
        public String description() {
            return "Контроль отчёта";
        }

        @Override
        public List<Violation> check(SourceFile source) {
            String message = "Копия " + JAVA + ", " + CONFIG + ", " + MAIL + ", " + PHONE + ", " + CARD;
            String explanation = "Дополнительно — https://demo:" + DIRECT + "@host.invalid/report";
            return List.of(new Violation(errorLevel(), errorType(), code(), name(), source.path(), 3,
                    message, Confidence.PROBABLE, List.of(
                    new Step(source.path(), 2, "Значение " + CONFIG, 1),
                    new Step(source.path(), 3, "Bearer " + HEADER + " / " + JAVA, 1)),
                    new FindingEvidence(FindingEvidence.Kind.FLOW, 12, 3, 25, explanation)));
        }
    }

    @Test
    public void redactionPrecedesAllWritersEvenWithoutSecurityRules(@TempDir Path temp) throws IOException {
        Path directory = Files.createDirectories(temp.resolve(MAIL));
        Path snapshots = Files.createDirectories(temp.resolve("output"));
        Path source = directory.resolve("Example.java");
        Files.writeString(source, """
                class Example {
                    public String copy() {
                        String password = "%1$s";
                        use("%1$s");
                        return "%1$s";
                    }
                    public void use(String ignored) {}
                }
                """.formatted(JAVA));
        Files.writeString(temp.resolve("application.properties"), "db.password=${ENV:" + CONFIG + "}\n");
        Scanner scanner = new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(), List.of(new EchoRule(), new DuplicateStringLiteralRule()),
                (position, total, rule) -> {}, RuleSettings.empty());
        ReflectionTestUtils.setField(scanner, "insights", true);
        ReflectionTestUtils.setField(scanner, "saveBaseline", snapshots.resolve("test.snapshot").toString());
        ReflectionTestUtils.setField(scanner, "cacheDir", snapshots.resolve("cache").toString());
        ScanResult result = scanner.scan(temp);
        assertThat(result.failedFiles()).isEmpty();
        assertThat(result.violations()).extracting(Violation::ruleCode).containsExactlyInAnyOrder("jr:195", "jr:9001");
        Violation report = result.violations().stream().filter(issue -> issue.ruleCode().equals("jr:9001"))
                .findFirst().orElseThrow();
        assertThat(report.file()).isEqualTo(source);
        assertThat(report.evidence().column()).isEqualTo(12);
        assertThat(report.evidence().endColumn()).isEqualTo(25);
        assertThat(report.message()).contains(PrivateText.MASK).doesNotContain(MARKERS);
        assertThat(report.reportMessage()).doesNotContain(MARKERS);
        assertThat(report.evidence().explanation()).contains(PrivateText.MASK).doesNotContain(MARKERS);
        assertThat(result.insights().details().get(report)).isNotNull();
        assertThat(new ReportFormatter().format(result)).doesNotContain(MARKERS);
        new FilePrinter(new ReportFormatter(), snapshots.resolve("report.txt")).print(result);
        new MarkdownPrinter(snapshots.resolve("report.md")).print(result);
        new HtmlPrinter(snapshots.resolve("report.html")).print(result);
        new SarifPrinter(snapshots.resolve("report.sarif")).print(result);
        new XlsxPrinter(snapshots.resolve("report.xlsx")).print(result);
        assertThat(snapshots.resolve("test.snapshot")).isRegularFile();
        try (Stream<Path> paths = Files.walk(snapshots)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                if (path.toString().endsWith(".xlsx")) {
                    checkWorkbook(path);
                } else {
                    assertThat(new String(Files.readAllBytes(path), StandardCharsets.UTF_8))
                            .as(path.getFileName().toString()).doesNotContain(MARKERS);
                }
            }
        }
    }

    public static void checkWorkbook(Path file) throws IOException {
        int xml = 0;
        try (ZipFile archive = new ZipFile(file.toFile())) {
            for (ZipEntry entry : archive.stream().toList()) {
                if (entry.getName().endsWith(".xml")) {
                    xml++;
                    try (InputStream input = archive.getInputStream(entry)) {
                        assertThat(new String(input.readAllBytes(), StandardCharsets.UTF_8))
                                .as(entry.getName()).doesNotContain(MARKERS);
                    }
                }
            }
        }
        assertThat(xml).isGreaterThan(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "password=demoSentinel932", "'client-secret': 'demoSentinel932'",
            "{\"apiKey\":\"demoSentinel932\"}", "https://demo:demoSentinel932@host.invalid/",
            "Authorization: Bearer demoSentinel932", "sessionId=demoSentinel932",
            "x?access_token=demoSentinel932", "secret = \"multi word demoSentinel932\""
    })
    public void protectsIndependentSourceFragments(String text) {
        assertThat(PrivateText.mask(text)).contains(PrivateText.MASK).doesNotContain(DIRECT);
    }

    @Test
    public void retainsUsefulSourceLocationsAndIdentifiers() {
        String text = "Правило jr:155 · Example.java:789 · password.length = 12 · userId=12345678";
        assertThat(PrivateText.mask(text)).isEqualTo(text);
    }
}

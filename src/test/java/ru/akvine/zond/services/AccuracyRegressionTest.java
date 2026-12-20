package ru.akvine.zond.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import accuracy.CauseCases;
import accuracy.SessionCase;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.printers.SarifPrinter;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;
import ru.akvine.zond.rules.logical.AlwaysNullDereferenceRule;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;
import ru.akvine.zond.rules.logical.PureCallResultIgnoredRule;

/** Компилируем и проверяем одни и те же исходники. Номера строк получаем от JVM и из мест выброса. */
public class AccuracyRegressionTest {
    @TempDir
    Path root;

    public Scanner scanner() {
        return new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(), List.of(new LostExceptionCauseRule(), new PureCallResultIgnoredRule(),
                new AlwaysNullDereferenceRule(), new PossibleNullDereferenceRule()),
                (number, count, rule) -> {}, RuleSettings.empty());
    }

    public Path fixture(String name) throws IOException {
        return Files.copy(Path.of("src/test/java/accuracy", name), root.resolve(name));
    }

    @Test
    public void lostCauseTracksActualThrownObjectOnEachPath() throws IOException {
        List<String> source = Files.readAllLines(fixture("CauseCases.java"));
        List<Runnable> cases = List.of(CauseCases::direct, CauseCases::alias, CauseCases::lost,
                CauseCases::throughVariable, () -> CauseCases.branch(true), () -> CauseCases.branch(false));
        List<Integer> expected = new ArrayList<>();
        for (Runnable action : cases) {
            Throwable failure = catchThrowable(action::run);
            assertThat(failure).isInstanceOf(IllegalStateException.class);
            if (failure.getCause() == null) {
                int line = failure.getStackTrace()[0].getLineNumber();
                if (source.get(line - 1).contains("IllegalStateException failure =")) {
                    line++;
                }
                expected.add(line);
            }
        }
        assertThat(expected).hasSize(3);
        ScanResult result = scanner().scan(root, ScanOptions.defaults().withOnlyRules("jr:105"));
        assertThat(result.violations()).extracting(Violation::line).containsExactlyElementsOf(expected);
    }

    @Test
    public void runtimeFailuresAgreeWithFlowAndPurityAcrossThreadsAndCache() throws IOException {
        fixture("SessionCase.java");
        Throwable twice = catchThrowable(() -> SessionCase.twice(new SessionCase()));
        Throwable direct = catchThrowable(SessionCase::direct);
        assertThat(twice).isInstanceOf(NullPointerException.class);
        assertThat(direct).isInstanceOf(NullPointerException.class);
        assertThat(SessionCase.once(new SessionCase())).isEqualTo(2);
        Scanner scanner = scanner();
        setField(scanner, "cacheDir", root.resolve("cache").toString());
        ScanResult first = scanner.scan(root);
        assertThat(first.violations()).extracting(Violation::ruleCode).containsExactly("jr:323", "jr:323");
        assertThat(first.violations()).extracting(Violation::line)
                .containsExactly(twice.getStackTrace()[0].getLineNumber(), direct.getStackTrace()[0].getLineNumber());
        for (int threads : List.of(2, 4, 10)) {
            ScanOptions options = ScanOptions.defaults().withThreads(threads);
            assertThat(scanner.scan(root, options).violations()).isEqualTo(first.violations());
        }
        assertThat(scanner.scan(root, ScanOptions.defaults().withOnlyRules("jr:455")).violations()).isEmpty();
    }

    @Test
    public void partialSarifDescribesCoverageAndRetainsLocationWhenConfidenceIsHidden() throws IOException {
        fixture("SessionCase.java");
        ScanResult result = scanner().scan(root, ScanOptions.defaults().withMissingDependencies(List.of("a:b:1")));
        assertThat(result.insights().partial()).isTrue();
        Path sarif = root.resolve("result.sarif");
        String report = new SarifPrinter(sarif).render(result);
        assertThat(report).contains("\"partialAnalysis\": true", "\"startColumn\": ", "\"evidence\": \"FLOW\"", "a:b:1");
        assertThat(new SarifPrinter(sarif, false).render(result))
                .contains("\"startColumn\": ", "\"partialAnalysis\": true")
                .doesNotContain("\"evidence\"", "\"confidence\"");
    }

    @Test
    public void malformedAndBinarySourcesDoNotHideFindingsInValidFiles() throws IOException {
        fixture("SessionCase.java");
        Files.writeString(root.resolve("Malformed.java"), "class Malformed { List<`Item> items; }");
        String padding = Character.toString(0).repeat(4096);
        Files.writeString(root.resolve("Binary.java"), padding + "class Binary {}" + padding);

        ScanResult result = scanner().scan(root, ScanOptions.defaults().withThreads(2));

        assertThat(result.insights().partial()).isTrue();
        assertThat(result.failedFiles()).extracting(path -> path.getFileName().toString())
                .containsExactlyInAnyOrder("Malformed.java", "Binary.java");
        assertThat(result.violations()).extracting(Violation::ruleCode).containsExactly("jr:323", "jr:323");
        assertThat(result.insights().summary())
                .anyMatch(line -> line.contains("Malformed.java") && line.contains("Binary.java"));
    }

    @Test
    public void recoveredIdentifierKeepsFindingsAndLocationButCannotReplaceACompleteBaseline() throws IOException {
        Scanner scanner = scanner();
        Path snapshot = root.resolve("baseline.txt");
        setField(scanner, "saveBaseline", snapshot.toString());
        Path file = root.resolve("Malformed.java");
        Files.writeString(file, "class Malformed {}");
        scanner.scan(root);
        byte[] before = Files.readAllBytes(snapshot);

        String source = """
                class Malformed {
                    List<`Item`> items;
                    int size() {
                        String value = null;
                        return value.length();
                    }
                }
                """;
        Files.writeString(file, source);
        ScanResult result = scanner.scan(root, ScanOptions.defaults().withThreads(2));
        assertThat(result.insights().partial()).isTrue();
        assertThat(result.failedFiles()).isEmpty();
        assertThat(result.violations()).extracting(Violation::ruleCode).containsExactly("jr:323");
        assertThat(result.violations()).extracting(Violation::line).containsExactly(5);
        assertThat(result.insights().summary())
                .anyMatch(line -> line.contains("Частично восстановлен") && line.contains("Malformed.java:2:10"))
                .anyMatch(line -> line.contains("Снимок не обновлён"));
        assertThat(Files.readAllBytes(snapshot)).isEqualTo(before);
        assertThat(Files.readString(file)).isEqualTo(source);
    }

    @Test
    public void incompleteInputsNeverOverwriteThePreviousBaseline() throws IOException {
        fixture("SessionCase.java");
        Scanner scanner = scanner();
        Path snapshot = root.resolve("baseline.txt");
        setField(scanner, "saveBaseline", snapshot.toString());
        scanner.scan(root);
        byte[] before = Files.readAllBytes(snapshot);
        Files.writeString(root.resolve("SessionCase.java"), "class SessionCase {}");
        ScanOptions missing = ScanOptions.defaults().withMissingDependencies(List.of("a:b:1"))
                .withThreads(2).withOnlyRules("jr:323").withChangedFiles(null);
        ScanResult result = scanner.scan(root, missing);
        assertThat(result.insights().summary()).anyMatch(line -> line.contains("a:b:1"))
                .anyMatch(line -> line.contains("Снимок не обновлён"));
        assertThat(Files.readAllBytes(snapshot)).isEqualTo(before);

        Path bad = Files.writeString(root.resolve("broken.jar"), "not a jar");
        ScanResult unreadable = scanner.scan(root, ScanOptions.defaults().withClasspath(List.of(bad)));
        assertThat(unreadable.insights().summary()).anyMatch(line -> line.contains("broken.jar"));
        assertThat(Files.readAllBytes(snapshot)).isEqualTo(before);
    }
}

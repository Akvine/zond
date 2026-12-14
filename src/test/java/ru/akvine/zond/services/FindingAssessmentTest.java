package ru.akvine.zond.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import com.github.javaparser.StaticJavaParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.loaders.FileSystemConfigLoader;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.loaders.FileSystemTextFileLoader;
import ru.akvine.zond.models.AnalysisCoverage;
import ru.akvine.zond.models.AnalysisRun;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;

public class FindingAssessmentTest {
    @TempDir
    Path root;

    public Violation issue(String code, Confidence confidence) {
        return new Violation(ErrorLevel.MAJOR, ErrorType.LOGICAL, code, "TestRule", root.resolve("A.java"),
                1, "Example", confidence);
    }

    public String sample(int correct, int count) {
        return IntStream.range(0, count)
                .mapToObj(index -> "case-" + index + "\tjr:105\tPROBABLE\t" + (index < correct ? "TP" : "FP"))
                .collect(Collectors.joining("\n", "", "\n"));
    }

    @Test
    public void collapseOnlyTheSameDereferenceAndPreserveAlternativeEvidence() {
        FindingAssessment judge = new FindingAssessment(new AnalysisCoverage(), ConfidenceCalibration.EMPTY);
        FindingEvidence direct = new FindingEvidence(FindingEvidence.Kind.FLOW, 3, 1, 8, "");
        Violation definite = issue("jr:323", Confidence.CONFIRMED).withEvidence(direct);
        Violation possible = issue("jr:324", Confidence.PROBABLE).withEvidence(direct);
        Violation wider = possible.withEvidence(new FindingEvidence(FindingEvidence.Kind.FLOW, 3, 1, 20, ""));
        Violation other = possible.withEvidence(new FindingEvidence(FindingEvidence.Kind.CALL_CHAIN, 3, 1, 8, ""));
        assertThat(judge.apply(List.of(possible, definite, wider, other))).containsExactly(definite, wider, other);
        assertThat(judge.apply(List.of(possible))).containsExactly(possible);
    }

    @Test
    public void limitsSurviveQuietModeButOnlyAffectedChainsAreDowngraded() {
        SourceFile file = new SourceFile(root.resolve("A.java"), StaticJavaParser.parse("class A { void run(){} }"));
        AnalysisRun run = new AnalysisRun(List.of(file), null, 64, false);
        AnalysisRun.limit(file.unit(), "Лимит запросов SMT");
        assertThat(run.partial()).isTrue();
        assertThat(run.coverage().summary()).anyMatch(text -> text.contains("SMT"));
        FindingAssessment judge = new FindingAssessment(run.coverage(), ConfidenceCalibration.EMPTY);
        Violation direct = issue("jr:323", Confidence.CONFIRMED);
        Violation chain = direct.withEvidence(new FindingEvidence(FindingEvidence.Kind.CALL_CHAIN, 4, ""));
        assertThat(judge.weigh(direct)).isSameAs(direct);
        assertThat(judge.weigh(chain).confidence()).isEqualTo(Confidence.PROBABLE);
        assertThat(run.coverage().limited(file.path(), 2)).isFalse();
    }

    @Test
    public void evidenceOfSyntaxSurvivesUnrelatedMissingDependencies() {
        AnalysisCoverage coverage = new AnalysisCoverage();
        coverage.inputs(new ru.akvine.zond.models.LoadResult(List.of(), List.of()), List.of("missing:jar:1"));
        FindingAssessment judge = new FindingAssessment(coverage, ConfidenceCalibration.EMPTY);
        Violation unseen = issue("jr:205", Confidence.CONFIRMED);
        Violation duplicate = issue("jr:256", Confidence.PROBABLE).confirmedBySyntax("Тела методов совпадают.");
        assertThat(judge.weigh(unseen).confidence()).isEqualTo(Confidence.PROBABLE);
        assertThat(judge.weigh(duplicate).confidence()).isEqualTo(Confidence.CONFIRMED);
        assertThat(judge.weigh(duplicate).evidence().kind()).isEqualTo(FindingEvidence.Kind.SYNTAX);
    }

    @Test
    public void calibrationIsPerRuleAndConfidenceAndCountsMissesSeparately() throws IOException {
        Path labels = Files.writeString(root.resolve("sample.tsv"), sample(20, 40)
                + "miss\tjr:105\t-\tFN\nclean\tjr:105\t-\tTN\n");
        ConfidenceCalibration model = ConfidenceCalibration.load(labels.toString());
        ConfidenceCalibration.Metrics metrics = model.metrics().get("jr:105");
        assertThat(metrics.precision()).isEqualTo(0.5);
        assertThat(metrics.recall()).isEqualTo(20.0 / 21);
        assertThat(metrics.f1()).isEqualTo(40.0 / 61);
        assertThat(metrics.tn()).isEqualTo(1);
        assertThat(model.signature()).isNotBlank();
        Violation finding = issue("jr:105", Confidence.PROBABLE);
        Violation calibrated = model.apply(finding);
        assertThat(calibrated.confidence()).isEqualTo(Confidence.SUSPICION);
        assertThat(calibrated.errorLevel()).isEqualTo(finding.errorLevel());
        assertThat(calibrated.evidence().explanation()).contains("20");
        assertThat(model.apply(issue("jr:105", Confidence.CONFIRMED)).confidence()).isEqualTo(Confidence.CONFIRMED);
        assertThat(model.apply(issue("jr:205", Confidence.PROBABLE)).confidence()).isEqualTo(Confidence.PROBABLE);
    }

    @Test
    public void sparseExcellentAndInvalidFeedback() throws IOException {
        Path labels = root.resolve("sample.tsv");
        Violation finding = issue("jr:105", Confidence.PROBABLE);
        for (String feedback : List.of(sample(0, 29), sample(39, 40), "# no reviews")) {
            Files.writeString(labels, feedback);
            ConfidenceCalibration model = ConfidenceCalibration.load(labels.toString());
            assertThat(model.apply(finding)).isSameAs(finding);
            assertThat(model.signature()).isEmpty();
        }
        for (String invalid : List.of(sample(1, 1) + sample(0, 1), "x\tjr:105\tUNKNOWN\tTP", "a\tb")) {
            Files.writeString(labels, invalid);
            assertThatThrownBy(() -> ConfidenceCalibration.load(labels.toString()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    public void reloadLabelsBeforeFilteringAndExposeTheDecisionInTheReport() throws IOException {
        Files.writeString(root.resolve("A.java"), """
                class A {
                    void run() {
                        try { run(); }
                        catch (Exception ex) { throw new IllegalStateException(); }
                    }
                }
                """);
        Scanner scanner = new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(), List.of(new LostExceptionCauseRule()),
                (number, count, rule) -> {}, RuleSettings.empty());
        Path labels = Files.writeString(root.resolve("sample.tsv"), sample(0, 40));
        setField(scanner, "labels", labels.toString());
        setField(scanner, "insights", true);
        ScanOptions threshold = ScanOptions.defaults().withMinConfidence(Confidence.PROBABLE);
        ScanResult result = scanner.scan(root, threshold);
        assertThat(result.lowConfidenceCount()).isOne();
        assertThat(result.violations()).isEmpty();
        assertThat(result.insights().summary()).anyMatch(text -> text.contains("FP 40"));
        ScanResult all = scanner.scan(root);
        assertThat(all.insights().details().get(all.violations().getFirst()).reason()).contains("Калибровка");
        Files.writeString(labels, sample(40, 40));
        assertThat(scanner.scan(root, threshold).violations()).hasSize(1);
    }
}

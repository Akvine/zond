package ru.akvine.zond.services;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.expr.MethodCallExpr;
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
import ru.akvine.zond.models.FindingContext;
import ru.akvine.zond.models.FindingContext.Completeness;
import ru.akvine.zond.models.FindingContext.Framework;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.FindingEvidence.Kind;
import ru.akvine.zond.models.FindingEvidence.Origin;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.printers.SarifPrinter;
import ru.akvine.zond.rules.Rule;
import ru.akvine.zond.rules.performance.MissingBatchProcessingRule;
import ru.akvine.zond.rules.performance.RepositoryCallInLoopRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import ru.akvine.zond.models.ModuleClasspath;
import ru.akvine.zond.rules.RuleCodes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class EvidenceContextTest {
    @TempDir
    public Path root;

    public Violation example(String code, Kind basis, int column, List<Origin> sites) {
        FindingEvidence proof = new FindingEvidence(basis, column, 1, column + 4, "", sites);
        return new Violation(ErrorLevel.MAJOR, ErrorType.LOGICAL, code, "Test", root.resolve("A.java"),
                1, "Example", Confidence.CONFIRMED).withEvidence(proof);
    }

    @Test
    public void gapInSameLineOfIntermediateMethodOnlyAffectsTheDependentCall() {
        SourceFile file = new SourceFile(root.resolve("B.java"),
                StaticJavaParser.parse("class B { void fire(){ one(); two(); } }"));
        AnalysisCoverage coverage = new AnalysisCoverage();
        coverage.register(file);
        List<MethodCallExpr> calls = file.nodesOf(MethodCallExpr.class);
        coverage.limit(calls.getFirst(), "Превышена глубина обхода");
        FindingAssessment judge = new FindingAssessment(coverage, ConfidenceCalibration.EMPTY);
        Violation before = example("jr:63", Kind.CALL_CHAIN, 3, List.of(Origin.at(file.path(), calls.getFirst())));
        Violation after = example("jr:63", Kind.CALL_CHAIN, 3, List.of(Origin.at(file.path(), calls.getLast())));
        Violation result = judge.weigh(before);
        assertThat(result.evidence().explanation()).contains("глубина обхода");
        assertThat(result.evidence().basis()).isEqualTo(Kind.CALL_CHAIN);
        assertThat(result.confidence()).isEqualTo(Confidence.PROBABLE);
        assertThat(judge.weigh(after)).isSameAs(after);
    }

    @Test
    public void aMissingDependencyAffectsFindingsThroughTheirActualOrigins() {
        Path helper = root.resolve("other/Read.java");
        ModuleClasspath.Scope local = new ModuleClasspath.Scope(List.of(), List.of(root), Set.of());
        ModuleClasspath.Scope incomplete = new ModuleClasspath.Scope(List.of(), List.of(root.resolve("other")),
                Set.of(), false, Set.of("demo:db:2"));
        AnalysisCoverage coverage = new AnalysisCoverage();
        coverage.libraries(new ModuleClasspath(Map.of(root, local, root.resolve("other"), incomplete)));
        Violation throughHelper = example("jr:63", Kind.CALL_CHAIN, 1, List.of(new Origin(helper, 9)));
        Violation independent = example("jr:63", Kind.CALL_CHAIN, 2, List.of(new Origin(root.resolve("Load.java"), 8)));
        assertThat(coverage.context(throughHelper).completeness()).isEqualTo(Completeness.MISSING_INPUTS);
        assertThat(coverage.context(independent).completeness()).isEqualTo(Completeness.COMPLETE);
        assertThat(coverage.missingInputs()).isTrue();
        FindingAssessment judge = new FindingAssessment(coverage, ConfidenceCalibration.EMPTY);
        Violation unused = example(RuleCodes.UNUSED_METHOD_RULE_CODE, Kind.SYNTAX, 8, List.of());
        assertThat(judge.weigh(unused)).isSameAs(unused);
    }

    @Test
    public void calibratedContextIsIsolatedAndDoesNotLowerTheConfidenceTwice() throws IOException {
        StringBuilder labels = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            labels.append(i).append("\tjr:63\tCONFIRMED\tFP\tCALL_CHAIN\n");
            labels.append("ok-").append(i).append("\tjr:63\tCONFIRMED\tTP\tINDIVIDUAL\n");
        }
        Path path = Files.writeString(root.resolve("labels.tsv"), labels);
        ConfidenceCalibration model = ConfidenceCalibration.load(path.toString());
        Violation direct = example("jr:63", Kind.INDIVIDUAL, 1, List.of());
        Violation chain = example("jr:63", Kind.CALL_CHAIN, 1, List.of());
        assertThat(model.apply(direct)).isSameAs(direct);
        Violation calibrated = model.apply(chain);
        assertThat(calibrated.confidence()).isEqualTo(Confidence.PROBABLE);
        assertThat(calibrated.evidence().basis()).isEqualTo(Kind.CALL_CHAIN);
        assertThat(model.apply(calibrated)).isSameAs(calibrated);
        assertThat(model.metrics().get("jr:63").precision()).isEqualTo(0.5);
        Files.writeString(path, "id\tjr:63\tCONFIRMED\tTP\tCALIBRATED");
        assertThatThrownBy(() -> ConfidenceCalibration.load(path.toString())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void commonEndpointAloneDoesNotImplyTheSameOperation() {
        Violation first = example("jr:63", Kind.INDIVIDUAL, 5, List.of());
        Violation second = example("jr:63", Kind.INDIVIDUAL, 25, List.of());
        Violation write = example("jr:91", Kind.INDIVIDUAL, 7, List.of(Origin.of(first)));
        List<Violation> findings = new ArrayList<>(List.of(first, second, write));
        OperationFindings.mergeWrites(findings);
        assertThat(findings).containsExactly(second, OperationFindings.linked(write, first));
        ScanResult result = new ScanResult(root, 1, 2, 0, findings, 0, false, List.of());
        String sarif = new SarifPrinter(root.resolve("result.sarif"), false).render(result);
        assertThat(sarif).contains("relatedRuleIds", "relatedLocations", "jr:63").doesNotContain("confidence");
        assertThat(findings.getLast().reportMessage()).contains("jr:63");
    }

    public ScanResult run(Rule... rules) {
        Scanner scanner = new Scanner(new FileSystemSourceLoader(), new FileSystemConfigLoader(),
                new FileSystemTextFileLoader(), List.of(rules), (number, count, rule) -> {}, RuleSettings.empty());
        return scanner.scan(root);
    }

    @Test
    public void twoSeparateUpdatesAndOneCallChainKeepBothRuleIds() throws IOException {
        Files.writeString(root.resolve("A.java"), """
                import java.sql.*;
                class A {
                    PreparedStatement stmt;
                    void store(int[] ids) throws Exception {
                        for (int id : ids) { stmt.executeUpdate(); stmt.executeUpdate(); }
                        for (int id : ids) { write(id); }
                    }
                    void write(int id) throws Exception { persist(id); }
                    void persist(int id) throws Exception { stmt.executeUpdate(); }
                }
                """);
        RepositoryCallInLoopRule work = new RepositoryCallInLoopRule();
        MissingBatchProcessingRule batch = new MissingBatchProcessingRule();
        assertThat(run(batch).violations()).hasSize(3);
        assertThat(run(work).violations()).hasSize(3);
        List<Violation> findings = run(batch, work).violations();
        assertThat(findings).hasSize(3);
        assertThat(findings).allMatch(issue -> !issue.evidence().relatedRules().isEmpty());
        assertThat(findings.stream().filter(issue -> issue.line() == 5)
                .map(issue -> issue.evidence().column()).distinct().count()).isEqualTo(2);
    }

    public String sample(String prefix, int count, String outcome, String context) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < count; i++) {
            text.append(prefix).append(i).append("\tjr:63\tCONFIRMED\t").append(outcome).append(context).append('\n');
        }
        return text.toString();
    }

    @Test
    public void protectsReviewedContextWithoutPoolingLabelsOrLosingCoverageInSarif() throws IOException {
        String common = sample("common", 35, "FP", "\tCALL_CHAIN");
        String exact = sample("full", 30, "TP", "\tCALL_CHAIN\tJDBC\tCOMPLETE");
        Path labels = Files.writeString(root.resolve("sample.tsv"), common);
        String previous = ConfidenceCalibration.load(labels.toString()).signature();
        Files.writeString(labels, common + exact + sample("short", 29, "TP", "\tCALL_CHAIN\tSPRING"));
        ConfidenceCalibration model = ConfidenceCalibration.load(labels.toString());
        assertThat(model.signature()).isNotEqualTo(previous);
        SourceFile source = new SourceFile(root.resolve("Dao.java"),
                StaticJavaParser.parse("import java.sql.*; class Dao { void process(){ save(); } }"));
        AnalysisCoverage coverage = new AnalysisCoverage();
        coverage.register(source);
        FindingAssessment judge = new FindingAssessment(coverage, model);
        Violation load = example("jr:63", Kind.CALL_CHAIN, 2, List.of(new Origin(source.path(), 1)));
        Violation complete = judge.apply(List.of(load)).getFirst();
        assertThat(complete.confidence()).isEqualTo(Confidence.CONFIRMED);
        assertThat(complete.evidence().context()).isEqualTo(new FindingContext(Framework.JDBC, Completeness.COMPLETE));
        coverage.inputs(new ru.akvine.zond.models.LoadResult(List.of(), List.of()), List.of("missing:jar:1"));
        Violation partial = judge.apply(List.of(load)).getFirst();
        assertThat(partial.confidence()).isEqualTo(Confidence.PROBABLE);
        assertThat(partial.evidence().context().completeness()).isEqualTo(Completeness.MISSING_INPUTS);
        ScanResult result = new ScanResult(root, 1, 1, 0, List.of(partial), 0, false, List.of());
        assertThat(new SarifPrinter(root.resolve("out.sarif"), true).render(result))
                .contains("confidenceBeforeCalibration", "JDBC", "MISSING_INPUTS", "originalEvidence", "CALL_CHAIN");
        assertThat(new SarifPrinter(root.resolve("out.sarif"), false).render(result))
                .doesNotContain("confidenceBeforeCalibration", "framework", "coverage");
        Violation sparse = load.withEvidence(load.evidence().withContext(
                new FindingContext(Framework.SPRING, Completeness.COMPLETE)));
        assertThat(model.apply(sparse).confidence()).isEqualTo(Confidence.PROBABLE);
    }

    @Test
    public void separatesIncompleteCallPathsAndRejectsUnknownContexts() throws IOException {
        String reviews = sample("chain", 35, "FP", "\tCALL_CHAIN\tSPRING\tLIMITED");
        Path labels = Files.writeString(root.resolve("labels.tsv"), reviews);
        ConfidenceCalibration model = ConfidenceCalibration.load(labels.toString());
        Violation warning = example("jr:63", Kind.CALL_CHAIN, 1, List.of());
        for (Framework framework : List.of(Framework.SPRING, Framework.JDBC)) {
            for (Completeness coverage : Completeness.values()) {
                FindingEvidence proof = warning.evidence().withContext(new FindingContext(framework, coverage));
                Confidence expected = framework == Framework.SPRING && coverage == Completeness.LIMITED
                        ? Confidence.PROBABLE : Confidence.CONFIRMED;
                assertThat(model.apply(warning.withEvidence(proof)).confidence()).isEqualTo(expected);
            }
        }
        for (String invalid : List.of("\tCALL_CHAIN\tTYPO", "\tCALL_CHAIN\tSPRING\tUNSPECIFIED",
                "\tCALL_CHAIN\tSPRING\tLIMITED\textra")) {
            Files.writeString(labels, sample("broken", 1, "FP", invalid));
            assertThatThrownBy(() -> ConfidenceCalibration.load(labels.toString())).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    public void prefersTheSpecificCauseOfAnIncompletePathAndHonorsReviewedPartialLabels() throws IOException {
        Violation load = example("jr:63", Kind.CALL_CHAIN, 2, List.of());
        Violation partial = load.withEvidence(load.evidence().withReason(Kind.PARTIAL, "Пропущен вызов")
                .withContext(new FindingContext(Framework.JDBC, Completeness.LIMITED)));
        String all = sample("partial", 40, "FP", "\tPARTIAL\tJDBC\tLIMITED");
        Path labels = Files.writeString(root.resolve("partial.tsv"), all);
        ConfidenceCalibration first = ConfidenceCalibration.load(labels.toString());
        assertThat(first.apply(partial).confidence()).isEqualTo(Confidence.PROBABLE);
        assertThat(first.apply(load)).isSameAs(load);
        Files.writeString(labels, all + sample("review", 30, "TP", "\tCALL_CHAIN\tJDBC\tLIMITED"));
        assertThat(ConfidenceCalibration.load(labels.toString()).apply(partial)).isSameAs(partial);
        Files.writeString(labels, sample("invalid", 1, "FP", "\tPARTIAL\tJDBC\tCOMPLETE"));
        assertThatThrownBy(() -> ConfidenceCalibration.load(labels.toString())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void derivesFrameworkOnlyFromRelevantSources() {
        assertThat(Framework.of(StaticJavaParser.parse("import org.springframework.stereotype.Service; class A {}")))
                .isEqualTo(Framework.SPRING);
        assertThat(Framework.of(StaticJavaParser.parse("import java.sql.*; import java.util.Map; class B {}")))
                .isEqualTo(Framework.JDBC);
        assertThat(Framework.of(StaticJavaParser.parse("import org.hibernate.Session; import jakarta.persistence.*; class C {}")))
                .isEqualTo(Framework.HIBERNATE);
        assertThat(Framework.of(StaticJavaParser.parse("import com.google.gson.Gson; import java.sql.*; class D {}")))
                .isEqualTo(Framework.MIXED);
    }
}

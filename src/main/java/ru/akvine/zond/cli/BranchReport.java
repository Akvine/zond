package ru.akvine.zond.cli;

import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.ScanInsights;
import ru.akvine.zond.models.ScanResult;
import ru.akvine.zond.models.Violation;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Пути в отчёте принадлежат проекту, даже если его ветка читалась из временного каталога. */
public record BranchReport(Path snapshot, Path project) {
    public ScanResult restore(ScanResult scan, Path target, String description) {
        List<Violation> findings = new ArrayList<>(scan.violations().size());
        // Равные по значению находки могут иметь разные номера вхождений и отпечатки.
        Map<Violation, ScanInsights.Detail> details = new IdentityHashMap<>(scan.insights().details().size());
        for (Violation original : scan.violations()) {
            Violation finding = restore(original);
            findings.add(finding);
            ScanInsights.Detail detail = scan.insights().details().get(original);
            if (detail != null) {
                details.put(finding, detail);
            }
        }
        List<String> summary = new ArrayList<>();
        summary.add(description);
        scan.insights().summary().forEach(line -> summary.add(restore(line)));
        ScanInsights insights = new ScanInsights(List.copyOf(summary), Collections.unmodifiableMap(details),
                scan.insights().absent(), scan.insights().partial());
        return new ScanResult(target, scan.filesCount(), scan.rulesCount(), scan.disabledRulesCount(),
                List.copyOf(findings), scan.suppressedCount(), scan.testsSkipped(),
                scan.failedFiles().stream().map(this::restore).toList(), scan.lowConfidenceCount(),
                scan.timings(), scan.checkNanos(), scan.changedFilesCount(), insights);
    }

    public Violation restore(Violation original) {
        List<Violation.Step> steps = original.steps().isEmpty() ? List.of() : original.steps().stream()
                .map(step -> new Violation.Step(restore(step.file()), step.line(), step.action(), step.task())).toList();
        FindingEvidence evidence = original.evidence();
        if (!evidence.origins().isEmpty()) {
            List<FindingEvidence.Origin> origins = evidence.origins().stream()
                    .map(origin -> new FindingEvidence.Origin(restore(origin.file()), origin.line())).toList();
            evidence = new FindingEvidence(evidence.kind(), evidence.column(), evidence.endLine(), evidence.endColumn(),
                    evidence.explanation(), origins);
        }
        return new Violation(original.errorLevel(), original.errorType(), original.ruleCode(), original.ruleName(),
                restore(original.file()), original.line(), restore(original.message()),
                original.confidence(), steps, evidence);
    }

    public Path restore(Path file) {
        return file.startsWith(snapshot) ? project.resolve(snapshot.relativize(file)) : file;
    }

    public String restore(String text) {
        return text.replace(snapshot.toString(), project.toString());
    }
}

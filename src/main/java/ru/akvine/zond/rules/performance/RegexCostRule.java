package ru.akvine.zond.rules.performance;

import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;

import java.util.ArrayList;
import java.util.List;

public abstract class RegexCostRule extends AbstractRule implements ProjectRule {
    private final int targetJava;

    public RegexCostRule(int targetJava) {
        this.targetJava = targetJava;
    }

    public abstract List<RegexAnalysis.Occurrence> occurrences(RegexAnalysis analysis);

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        List<Violation> findings = new ArrayList<>();
        for (RegexAnalysis.Occurrence occurrence : occurrences(RegexAnalysis.of(sourceFiles, targetJava))) {
            Violation finding = violation(occurrence.file(), occurrence.name(), occurrence.message());
            if (occurrence.input().conditional()) {
                finding = finding.withConfidence(Confidence.SUSPICION);
            } else if (occurrence.origin() != null && !occurrence.origin().exact()) {
                finding = finding.withConfidence(Confidence.PROBABLE);
            }
            findings.add(finding);
        }
        return findings;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}

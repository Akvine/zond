package ru.akvine.zond.rules.streams;

import org.springframework.beans.factory.annotation.Value;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;

import java.util.ArrayList;
import java.util.List;

/** Три рекомендации используют одну модель порядка, ленивости и фактического потребителя потока. */
public abstract class StreamSortRule extends AbstractRule implements ProjectRule {
    private int targetJava;

    @Value("${zond.scan.target-java:0}")
    public void setTargetJava(int targetJava) {
        this.targetJava = targetJava;
    }

    public abstract StreamSortAnalysis.Kind kind();

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        List<Violation> results = new ArrayList<>();
        for (StreamSortAnalysis.Finding finding : StreamSortAnalysis.of(sources, targetJava).findings()) {
            if (finding.kind() == kind()) {
                results.add(violation(finding.file(), finding.position(), finding.message()));
            }
        }
        return results;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.STREAM;
    }
}

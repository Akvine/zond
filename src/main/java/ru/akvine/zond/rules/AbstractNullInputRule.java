package ru.akvine.zond.rules;

import com.github.javaparser.ast.Node;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.support.CodeContexts;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Прямое нарушение контракта и тот же вывод из потока значений образуют одну диагностику. */
public abstract class AbstractNullInputRule extends AbstractFlowRule {
    private static final Set<String> NULL_POINTER = Set.of("NullPointerException");

    public record Position(Path path, int line, int column, int endLine, int endColumn) {
        public static Position of(Violation issue) {
            FindingEvidence site = issue.evidence();
            return new Position(issue.file(), issue.line(), site.column(), site.endLine(), site.endColumn());
        }
    }

    protected abstract List<Violation> inspectCalls(List<SourceFile> files);

    @Override
    public final List<Violation> checkProject(List<SourceFile> files, Set<FlowAnalysis.Kind> requested) {
        List<Violation> direct = inspectCalls(files);
        List<Violation> inferred = super.checkProject(files, requested);
        if (direct.isEmpty()) {
            return inferred;
        }
        if (inferred.isEmpty()) {
            return direct;
        }
        Set<Position> reported = new HashSet<>();
        List<Violation> merged = new ArrayList<>(direct);
        for (Violation issue : direct) {
            reported.add(Position.of(issue));
        }
        for (Violation issue : inferred) {
            if (issue.evidence().column() == 0 || reported.add(Position.of(issue))) {
                merged.add(issue);
            }
        }
        merged.sort(Comparator.comparing(Violation::file).thenComparingInt(Violation::line)
                .thenComparingInt(issue -> issue.evidence().column()));
        return merged;
    }

    protected boolean handled(Node call) {
        return CodeContexts.isCaught(call, NULL_POINTER);
    }

    @Override
    protected Violation violation(SourceFile sourceFile, Node node, String message) {
        return super.violation(sourceFile, node, message)
                .withEvidence(FindingEvidence.at(node, FindingEvidence.Kind.RULE, List.of()));
    }
}

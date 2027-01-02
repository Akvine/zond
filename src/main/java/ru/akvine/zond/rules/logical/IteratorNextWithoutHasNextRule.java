package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.iteration.IteratorChecks;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Component
public class IteratorNextWithoutHasNextRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.ITERATOR_NEXT_WITHOUT_HAS_NEXT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет Iterator.next() без проверки hasNext()";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        Map<SourceFile, List<IteratorChecks.Problem>> problems = IteratorChecks.index(sources);
        List<Violation> findings = new ArrayList<>();
        for (SourceFile source : sources) {
            for (IteratorChecks.Problem problem : problems.getOrDefault(source, List.of())) {
                if (problem.kind() == IteratorChecks.Kind.NEXT && !SnapshotIterator.firstRead(problem.call())) {
                    findings.add(violation(source, problem.call(), problem.kind().message()));
                }
            }
        }
        return findings;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}

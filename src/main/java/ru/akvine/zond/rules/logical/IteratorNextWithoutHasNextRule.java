package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.iteration.IteratorChecks;

import java.util.List;

@Component
public class IteratorNextWithoutHasNextRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.ITERATOR_NEXT_WITHOUT_HAS_NEXT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет Iterator.next() без проверки hasNext()";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return IteratorChecks.of(sourceFile).stream()
                .filter(problem -> problem.kind() == IteratorChecks.Kind.NEXT)
                .map(problem -> violation(sourceFile, problem.call(), problem.kind().message()))
                .toList();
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

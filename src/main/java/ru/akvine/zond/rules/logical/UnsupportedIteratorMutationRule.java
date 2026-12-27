package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.iteration.IteratorChecks;

@Component
public class UnsupportedIteratorMutationRule extends EnterpriseRule {
    public UnsupportedIteratorMutationRule() {
        super(RuleCodes.UNSUPPORTED_ITERATOR_MUTATION_RULE_CODE,
                "Проверяет поддержку операций изменения через итераторы коллекций фиксированного размера, снимков и неизменяемых представлений",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        IteratorChecks.inspect(scan, IteratorChecks.Kind.UNSUPPORTED);
    }
}

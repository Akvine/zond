package ru.akvine.zond.rules.streams;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.ReactiveFacts;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class ReactiveOperatorResultIgnoredRule extends EnterpriseRule {
    public ReactiveOperatorResultIgnoredRule() {
        super(RuleCodes.REACTIVE_OPERATOR_RESULT_IGNORED_RULE_CODE,
                "Результат реактивного оператора потерян, исходная цепочка остаётся прежней",
                ErrorLevel.MAJOR, ErrorType.STREAM, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("map", "filter", "timeout", "retry", "flatMap", "onErrorResume", "doOnError", "doOnNext", "then",
                "publishOn", "subscribeOn", "switchIfEmpty").filter(Evidence::discarded)
                .filter(c -> ReactiveFacts.onPublisher(scan, c))
                .forEach(c -> scan.report(c, "Сохраните или верните цепочку после " + c.getNameAsString()));
    }
}

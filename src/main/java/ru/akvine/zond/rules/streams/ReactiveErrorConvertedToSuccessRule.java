package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ReactiveFacts;
import ru.akvine.zond.rules.support.Review;

import java.util.Set;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class ReactiveErrorConvertedToSuccessRule extends EnterpriseRule {
    private static final Set<String> PUBLISHERS = Set.of("Mono", "Flux");

    public ReactiveErrorConvertedToSuccessRule() {
        super(RuleCodes.REACTIVE_ERROR_CONVERTED_TO_SUCCESS_RULE_CODE,
                "Ошибка реактивной записи заменена успешным завершением",
                ErrorLevel.MAJOR, ErrorType.STREAM, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("onErrorResume", "onErrorComplete").filter(c -> named(c, "onErrorComplete")
                || c.getArguments().stream().anyMatch(a -> a instanceof LambdaExpr l && l.getExpressionBody()
                        .filter(v -> v instanceof MethodCallExpr e && named(e, "empty") && PUBLISHERS.contains(receiver(e))).isPresent()))
                .filter(c -> c.getScope().filter(v -> inside(v).anyMatch(write -> ReactiveFacts.reactiveWrite(scan, write))).isPresent())
                .forEach(c -> scan.report(c, "Проверьте, должен ли вызывающий код узнать об ошибке записи"));
    }
}

package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.GuardedSize;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;

@Component
public class GroupedForCountRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.GROUPED_FOR_COUNT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет группировку со списком на каждый ключ, когда нужны только размеры групп";
    }

    @Override
    public List<Violation> check(SourceFile source) {
        List<Violation> result = new ArrayList<>();
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            if (!GroupedLists.counted(call) || call.getScope().isEmpty()) {
                continue;
            }
            Expression input = call.getScope().orElseThrow();
            if (!IterationBounds.isStream(input) || IterationBounds.isSmallSource(input)
                    || GuardedSize.smallSource(input, call) || LazyPipeline.insideDormantCallback(call)
                    || ConstantValues.isUnreachable(call, null) || TestClasses.isInside(call)) {
                continue;
            }
            result.add(violation(source, call.getName(),
                    "Из списков групп читаются только размеры. Для подсчёта храните один счётчик на ключ."
                            + " Передайте в группировку Collectors.summingInt(item -> 1) для Integer"
                            + " или Collectors.counting() для Long. Сохраните порядок ключей и проверку null."));
        }
        return result;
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

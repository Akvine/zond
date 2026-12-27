package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.algorithms.LinkedPositions;

import java.util.List;

@Component
public class LinkedListGetInLoopRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.LINKED_LIST_GET_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Повторный доступ по индексу в середине LinkedList";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(LinkedPositions::expensive)
                .map(call -> violation(sourceFile, call, "Операция '" + call
                        + "' ищет узел от ближайшего конца списка. Для полного обхода по индексам "
                        + "число переходов растёт квадратично. Используйте итератор или ArrayList"))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}

package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.FactoryDuplicates;

import java.util.ArrayList;
import java.util.List;

@Component
public class DuplicateFactoryKeyRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.DUPLICATE_FACTORY_KEY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторяющиеся элементы Set.of и ключи Map.of и Map.ofEntries";
    }

    @Override
    public List<Violation> check(SourceFile file) {
        List<Violation> results = new ArrayList<>();
        for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
            FactoryDuplicates duplicate = FactoryDuplicates.find(call);
            if (duplicate == null || ConstantValues.isUnreachable(call, null)) {
                continue;
            }
            String subject = duplicate.elements() ? "элемент" : "ключ";
            String positions = duplicate.spread() ? "в массиве на позициях " : "в аргументах ";
            String message = duplicate.factory() + " получает один и тот же " + subject + " " + positions
                    + duplicate.first() + " и " + duplicate.second()
                    + ". При таком повторе фабрика выбросит IllegalArgumentException. Удалите повтор или исправьте "
                    + subject + ".";
            Violation finding = violation(file, call, message);
            results.add(duplicate.reference() ? finding.withConfidence(Confidence.PROBABLE)
                    : finding.confirmedBySyntax("После упаковки в объекты значения равны по equals."));
        }
        return results;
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

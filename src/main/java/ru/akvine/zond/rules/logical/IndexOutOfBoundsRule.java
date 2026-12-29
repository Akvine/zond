package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.AbstractFlowRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.flow.FlowAnalysis;

import java.util.Set;

@Component
public class IndexOutOfBoundsRule extends AbstractFlowRule {
    @Override
    public String code() {
        return RuleCodes.INDEX_OUT_OF_BOUNDS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет индексы и диапазоны операций с массивами, строками и списками, "
                + "включая копирование, заполнение и результат indexOf без проверки на -1";
    }

    @Override
    protected Set<FlowAnalysis.Kind> kinds() {
        return Set.of(FlowAnalysis.Kind.INDEX_OUT_OF_BOUNDS);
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

package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.AbstractFlowRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.flow.FlowAnalysis;

import java.util.Set;

@Component
public class InvalidRandomRangeRule extends AbstractFlowRule {
    @Override
    public String code() {
        return RuleCodes.INVALID_RANDOM_RANGE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Обнаруживает недопустимые границы генератора случайных чисел и отрицательный размер потока";
    }

    @Override
    public Set<FlowAnalysis.Kind> kinds() {
        return Set.of(FlowAnalysis.Kind.INVALID_RANDOM_RANGE);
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

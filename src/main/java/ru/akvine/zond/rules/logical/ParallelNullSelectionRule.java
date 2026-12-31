package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.AbstractFlowRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.flow.FlowAnalysis;

import java.util.Set;

@Component
public class ParallelNullSelectionRule extends AbstractFlowRule {
    @Override
    public String code() {
        return RuleCodes.PARALLEL_NULL_SELECTION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Параллельный поток может выбрать null при обработке части элементов";
    }

    @Override
    public Set<FlowAnalysis.Kind> kinds() {
        return Set.of(FlowAnalysis.Kind.PARALLEL_NULL_SELECTION);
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

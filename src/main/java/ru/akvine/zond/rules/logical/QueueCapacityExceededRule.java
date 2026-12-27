package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.AbstractFlowRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.flow.FlowAnalysis;

import java.util.Set;

@Component
public class QueueCapacityExceededRule extends AbstractFlowRule {
    @Override
    public String code() {
        return RuleCodes.QUEUE_CAPACITY_EXCEEDED_RULE_CODE;
    }

    @Override
    public String description() {
        return "Добавление элементов сверх оставшейся вместимости ограниченной очереди";
    }

    @Override
    protected Set<FlowAnalysis.Kind> kinds() {
        return Set.of(FlowAnalysis.Kind.QUEUE_CAPACITY);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}

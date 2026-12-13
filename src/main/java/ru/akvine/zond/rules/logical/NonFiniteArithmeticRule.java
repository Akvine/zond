package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.AbstractFlowRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.flow.FlowAnalysis;

import java.util.Set;

@Component
public class NonFiniteArithmeticRule extends AbstractFlowRule {
    @Override
    public String code() {
        return RuleCodes.NON_FINITE_ARITHMETIC_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет операции с float и double, которые гарантированно дают NaN или бесконечность";
    }

    @Override
    protected Set<FlowAnalysis.Kind> kinds() {
        return Set.of(FlowAnalysis.Kind.NON_FINITE_ARITHMETIC);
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

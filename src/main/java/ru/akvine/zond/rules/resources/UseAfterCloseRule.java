package ru.akvine.zond.rules.resources;

import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.AbstractFlowRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.flow.FlowAnalysis;

/** Анализ жизненного цикла ресурса учитывает псевдонимы, ветвления и try-with-resources. */
@Component
public class UseAfterCloseRule extends AbstractFlowRule {
    @Override
    public String code() {
        return RuleCodes.USE_AFTER_CLOSE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет обращение к потоку, соединению или сессии после того, как их закрыли";
    }

    @Override
    public Set<FlowAnalysis.Kind> kinds() {
        return Set.of(FlowAnalysis.Kind.USE_AFTER_CLOSE);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.RESOURCE;
    }
}

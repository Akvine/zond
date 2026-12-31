package ru.akvine.zond.rules.streams;

import org.springframework.stereotype.Component;
import ru.akvine.zond.rules.RuleCodes;

@Component
public class SortBeforeUnorderedTerminalRule extends StreamSortRule {
    @Override
    public String code() {
        return RuleCodes.SORT_BEFORE_UNORDERED_TERMINAL_RULE_CODE;
    }

    @Override
    public String description() {
        return "Выявляет выполняемую сортировку перед операцией, результат которой не зависит от порядка элементов";
    }

    @Override
    public StreamSortAnalysis.Kind kind() {
        return StreamSortAnalysis.Kind.UNORDERED;
    }
}

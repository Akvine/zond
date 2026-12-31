package ru.akvine.zond.rules.streams;

import org.springframework.stereotype.Component;
import ru.akvine.zond.rules.RuleCodes;

@Component
public class FilterAfterSortRule extends StreamSortRule {
    @Override
    public String code() {
        return RuleCodes.FILTER_AFTER_SORT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Выявляет отбор после сортировки, когда отбор можно выполнить раньше";
    }

    @Override
    public StreamSortAnalysis.Kind kind() {
        return StreamSortAnalysis.Kind.FILTER;
    }
}

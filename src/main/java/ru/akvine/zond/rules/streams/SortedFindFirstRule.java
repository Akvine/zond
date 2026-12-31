package ru.akvine.zond.rules.streams;

import org.springframework.stereotype.Component;
import ru.akvine.zond.rules.RuleCodes;

@Component
public class SortedFindFirstRule extends StreamSortRule {
    @Override
    public String code() {
        return RuleCodes.SORTED_FIND_FIRST_RULE_CODE;
    }

    @Override
    public String description() {
        return "Выявляет сортировку всего потока ради поиска первого элемента";
    }

    @Override
    public StreamSortAnalysis.Kind kind() {
        return StreamSortAnalysis.Kind.FIRST;
    }
}

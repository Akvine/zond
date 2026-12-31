package ru.akvine.zond.rules.performance;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.akvine.zond.rules.RuleCodes;

import java.util.List;

@Component
public class RegexInLoopRule extends RegexCostRule {
    public RegexInLoopRule() {
        this(0);
    }

    @Autowired
    public RegexInLoopRule(@Value("${zond.scan.target-java:0}") int targetJava) {
        super(targetJava);
    }

    @Override
    public String code() {
        return RuleCodes.REGEX_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторную компиляцию регулярных выражений в циклах, потоках и обработчиках элементов";
    }

    @Override
    public List<RegexAnalysis.Occurrence> occurrences(RegexAnalysis analysis) {
        return analysis.direct();
    }
}

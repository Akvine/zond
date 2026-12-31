package ru.akvine.zond.rules.performance;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.akvine.zond.rules.RuleCodes;

import java.util.List;

@Component
public class HiddenRegexInHotMethodRule extends RegexCostRule {
    public HiddenRegexInHotMethodRule() {
        this(0);
    }

    @Autowired
    public HiddenRegexInHotMethodRule(@Value("${zond.scan.target-java:0}") int targetJava) {
        super(targetJava);
    }

    @Override
    public String code() {
        return RuleCodes.HIDDEN_REGEX_IN_HOT_METHOD_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторную компиляцию регулярных выражений в методах, вызываемых при обработке данных";
    }

    @Override
    public List<RegexAnalysis.Occurrence> occurrences(RegexAnalysis analysis) {
        return analysis.delegated();
    }
}

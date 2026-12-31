package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.QueryAnalysis.Selection;
import ru.akvine.zond.rules.support.QueryUse;

import java.util.ArrayList;
import java.util.List;

@Component
public class InMemoryFilteringRule extends SelectionRule {
    @Override
    public String code() {
        return RuleCodes.IN_MEMORY_FILTERING_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет отбор записей в памяти после неограниченной загрузки из репозитория";
    }

    @Override
    public List<Violation> inspect(SourceFile source, List<Selection> selections) {
        List<Violation> findings = new ArrayList<>();
        for (Selection selection : selections) {
            QueryUse use = selection.use();
            if (use.kind() != QueryUse.Kind.FILTER && !(selection.all() && use.scalar())) {
                continue;
            }
            String advice = use.scalar() ? "Для подсчёта или проверки наличия используйте count или existsBy."
                    : "Если условие выражается в запросе, перенесите отбор в хранилище."
                    + " Проверьте эквивалентность сравнений, включая null и регистр строк.";
            String message = "Метод " + selection.call().getNameAsString() + " загружает " + selection.rows()
                    + " до " + use.site().getNameAsString() + " в памяти. " + advice;
            Violation risk = violation(source, selection.call().getName(), message);
            findings.add(selection.describe(risk, selection.call().getName(), explainPaths()));
        }
        return findings;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}

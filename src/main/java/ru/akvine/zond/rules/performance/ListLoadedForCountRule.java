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
public class ListLoadedForCountRule extends SelectionRule {
    @Override
    public String code() {
        return RuleCodes.LIST_LOADED_FOR_COUNT_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет загрузку записей ради их числа или проверки существования";
    }

    @Override
    public List<Violation> inspect(SourceFile source, List<Selection> selections) {
        List<Violation> findings = new ArrayList<>();
        for (Selection selection : selections) {
            QueryUse use = selection.use();
            if (!use.scalar()) {
                continue;
            }
            boolean count = use.kind() == QueryUse.Kind.COUNT;
            String message = "Метод " + selection.call().getNameAsString() + " загружает " + selection.rows()
                    + (count ? ", хотя используется только число записей. " : ", хотя важен только факт наличия записей. ")
                    + (count ? "Выполните подсчёт в хранилище через count или COUNT."
                    : "Проверьте наличие через existsBy или запрос с ограничением в одну строку.")
                    + " Сохраните условия отбора и правила подсчёта дубликатов.";
            Violation risk = violation(source, selection.call().getName(), message);
            if (selection.all()) {
                risk = risk.withLevel(ErrorLevel.MAJOR);
            }
            findings.add(selection.describe(risk, selection.call().getName(), explainPaths()));
        }
        return findings;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}

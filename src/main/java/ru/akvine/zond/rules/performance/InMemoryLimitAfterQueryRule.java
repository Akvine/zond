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
public class InMemoryLimitAfterQueryRule extends SelectionRule {
    @Override
    public String code() {
        return RuleCodes.IN_MEMORY_LIMIT_AFTER_QUERY_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет ограничение и выбор первой записи в памяти после загрузки из репозитория";
    }

    @Override
    public List<Violation> inspect(SourceFile source, List<Selection> selections) {
        List<Violation> findings = new ArrayList<>();
        for (Selection selection : selections) {
            QueryUse use = selection.use();
            if (use.kind() != QueryUse.Kind.CUT) {
                continue;
            }
            String operation = use.site().getNameAsString();
            String message = "Метод " + selection.call().getNameAsString() + " загружает " + selection.rows()
                    + " до операции " + operation + "." + (use.sorted() ? " Данные сортируются в памяти." : "")
                    + " Если порядок и границы можно воспроизвести в запросе, задайте их через ORDER BY,"
                    + " Pageable или Limit. Сохраните поведение для пустого результата.";
            Violation risk = violation(source, use.site().getName(), message);
            if (selection.all()) {
                risk = risk.withLevel(ErrorLevel.MAJOR);
            }
            findings.add(selection.describe(risk, use.site().getName(), explainPaths()));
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

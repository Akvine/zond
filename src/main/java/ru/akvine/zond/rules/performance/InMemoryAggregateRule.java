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
public final class InMemoryAggregateRule extends SelectionRule {
    @Override
    public String code() {
        return RuleCodes.IN_MEMORY_AGGREGATE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет загрузку записей ради вычисления агрегата в памяти";
    }

    @Override
    public List<Violation> inspect(SourceFile source, List<Selection> selections) {
        List<Violation> findings = new ArrayList<>();
        for (Selection selection : selections) {
            QueryUse use = selection.use();
            if (use.kind() != QueryUse.Kind.AGGREGATE) {
                continue;
            }
            String name = use.site().getNameAsString();
            String operation = name.equals("collect") ? QueryUse.collector(use.site()) : name;
            String message = "Метод " + selection.call().getNameAsString() + " загружает " + selection.rows()
                    + " ради вычисления " + operation + " в памяти."
                    + " Если хранилище поддерживает такую операцию, верните агрегат или первую строку"
                    + " в нужном порядке. Сверьте правила сравнения, переполнения, округления, null и пустой выборки.";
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

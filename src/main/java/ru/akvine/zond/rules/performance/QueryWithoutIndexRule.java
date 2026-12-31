package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Запрос по колонке, на которой нет индекса. Проверяются методы Spring Data и выполняемые SQL и JPQL.
 * По исходникам нельзя оценить размер таблицы, статистику и выбор плана оптимизатором.
 */
@Component
public class QueryWithoutIndexRule extends AbstractContextRule {
    @Override
    public String code() {
        return RuleCodes.QUERY_WITHOUT_INDEX_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сверяет SQL, JPQL и методы Spring Data с индексами, видимыми в миграциях модуля";
    }

    // Отсутствие индекса видно точно, но мешает оно только на большой таблице - а ее размер неизвестен
    @Override
    public Confidence confidence() {
        return Confidence.SUSPICION;
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (IndexAccess.Issue issue : IndexAccess.of(context, IndexAccess.Kind.DERIVED)) {
            String scope = issue.alternative() ? " Для одной из ветвей OR" : " Для этого условия";
            String message = issue.detail() + scope + " в миграциях нет подходящего ведущего столбца индекса."
                    + " На большой таблице проверьте план и избирательность фильтра перед созданием индекса.";
            violations.add(violation(issue.file(), issue.line(), message).withConfidence(confidence()));
        }
        for (IndexAccess.Issue issue : IndexAccess.of(context, IndexAccess.Kind.MISSING)) {
            String scope = issue.alternative() ? "Для одной из ветвей OR" : "Для фильтра или соединения";
            String message = scope + " по '" + issue.detail() + "' в миграциях не найден подходящий"
                    + " ведущий столбец индекса. На большой таблице проверьте план, число просмотренных строк"
                    + " и избирательность условия.";
            violations.add(violation(issue.file(), issue.line(), message).withConfidence(confidence()));
        }
        violations.sort(Comparator.comparing(Violation::file).thenComparingInt(Violation::line));
        return violations;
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

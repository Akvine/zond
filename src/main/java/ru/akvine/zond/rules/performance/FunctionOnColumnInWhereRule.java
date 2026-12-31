package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.QueryTexts;

import java.util.List;
import java.util.Optional;

/**
 * Функция над колонкой в условии: WHERE LOWER(email) = ?, DATE(created_at) = ?. Обычный индекс хранит значения
 * колонки как есть, и для такого сравнения его может быть недостаточно. Если в миграциях
 * есть индекс по выражению (CREATE INDEX ... ON users (lower(email))), находки нет.
 */
@Component
public class FunctionOnColumnInWhereRule extends AbstractContextRule {
    @Override
    public String code() {
        return RuleCodes.FUNCTION_ON_COLUMN_IN_WHERE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует запросы в коде и мапперах MyBatis и ищет функции над колонкой в условии WHERE"
                + " (LOWER(email) = ?), которые могут помешать поиску по индексу";
    }

    // Применимость индекса зависит также от статистики и выбранного плана выполнения.
    @Override
    public Confidence confidence() {
        return Confidence.SUSPICION;
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        return IndexAccess.of(context, IndexAccess.Kind.EXPRESSION).stream().map(issue -> violation(
                issue.file(), issue.line(),
                "Операция '" + issue.detail() + "' в условии может помешать поиску по обычному индексу."
                        + " Проверьте план запроса и возможность сравнивать колонку без преобразования"
                        + " или создать индекс по выражению.").withConfidence(confidence())).distinct().toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    public Optional<String> findFunctionOnColumn(QueryTexts.QueryText query, QueryIndexLookup lookup) {
        return IndexAccess.inspect(query, lookup, true).stream()
                .filter(issue -> issue.kind() == IndexAccess.Kind.EXPRESSION).map(IndexAccess.Issue::detail).findFirst();
    }
}

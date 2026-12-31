package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;

import java.util.List;

@Component
public class LikeWithLeadingWildcardRule extends AbstractContextRule {
    @Override
    public String code() {
        return RuleCodes.LIKE_WITH_LEADING_WILDCARD_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет запросы с LIKE, шаблон которого начинается с % или _";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return checkContext(new ScanContext(sourceFile.path(), List.of(sourceFile), List.of(), List.of()));
    }

    @Override
    public Confidence confidence() {
        return Confidence.SUSPICION;
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        return IndexAccess.of(context, IndexAccess.Kind.WILDCARD).stream().map(issue -> violation(
                issue.file(), issue.line(), "Шаблон LIKE начинается с % или _. Обычный индекс может не помочь"
                        + " в поиске без фиксированного префикса. Проверьте план запроса и объём данных.")
                .withConfidence(confidence())).distinct().toList();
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

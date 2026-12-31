package ru.akvine.zond.rules.performance;

import ru.akvine.zond.enums.Confidence;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;

import java.util.ArrayList;
import java.util.List;

@Component
public class OffsetPaginationRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.OFFSET_PAGINATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет постраничную выдачу через смещение (OFFSET, PageRequest, Pageable в"
                + " обработчике запроса) и советует keyset-пагинацию";
    }

    // Смещение видно точно, но мешает оно только на большой таблице и на дальних страницах - а этого по коду не узнать
    @Override
    public Confidence confidence() {
        return Confidence.SUSPICION;
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        List<Violation> findings = new ArrayList<>();
        for (OffsetAnalysis.Occurrence occurrence : OffsetAnalysis.of(sourceFiles).occurrences()) {
            if (!occurrence.deep()) {
                findings.add(violation(occurrence.file(), occurrence.site(),
                        "Постраничная выдача через смещение (" + occurrence.label()
                                + "). Проверьте стоимость дальних страниц. Для больших выгрузок может подойти"
                                + " keyset-пагинация по стабильному уникальному ключу"
                                + " (WHERE id > :lastId ORDER BY id LIMIT :size)."));
            }
        }
        return findings;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }
}

package ru.akvine.zond.rules.performance;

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
public class DeepOffsetPaginationRule extends AbstractRule implements ProjectRule {
    @Override
    public String code() {
        return RuleCodes.DEEP_OFFSET_PAGINATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет обход всей таблицы постранично через OFFSET: цикл, который двигает номер"
                + " страницы или смещение";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        List<Violation> findings = new ArrayList<>();
        DataSteps steps = explainPaths() ? new DataSteps(sourceFiles) : null;
        for (OffsetAnalysis.Occurrence occurrence : OffsetAnalysis.of(sourceFiles).occurrences()) {
            if (occurrence.deep()) {
                Violation finding = violation(occurrence.file(), DataSteps.location(occurrence.site()),
                        "Постраничный обход со смещением (" + occurrence.label()
                                + "). При каждом запросе база может заново просматривать пропущенные строки."
                                + " При фиксированном размере страницы суммарная работа может расти как O(N²)."
                                + " Для последовательной выгрузки используйте стабильный уникальный порядок"
                                + " и переход по ключу (WHERE id > :lastId ORDER BY id LIMIT :size) либо курсор.");
                if (steps != null) {
                    OffsetProgress.Evidence evidence = occurrence.evidence();
                    steps.add(evidence.loop(), "цикл постраничной обработки");
                    steps.add(evidence.number(), "номер страницы или позиция изменяются между проходами");
                    steps.calls(evidence.calls(), "передача позиции");
                    steps.add(occurrence.site(), "задание смещения");
                    if (evidence.execution() != occurrence.site()) {
                        steps.add(evidence.execution(), "получение страницы с этим смещением");
                    }
                    finding = steps.finish(finding);
                }
                findings.add(finding);
            }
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

package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.performance.MapIterationScan;
import ru.akvine.zond.rules.performance.RepeatedSearchRule;

import java.util.List;

@Component
public class AccessOrderIterationRule extends RepeatedSearchRule {
    @Override
    public String code() {
        return RuleCodes.ACCESS_ORDER_ITERATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Обнаруживает чтение, меняющее порядок LinkedHashMap во время её обхода";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        return MapIterationScan.analyze(sources, targetJava()).stream()
                .filter(MapIterationScan.Visit::invalidation)
                .map(visit -> violation(visit.source(), visit.site(),
                        "LinkedHashMap создана с accessOrder=true. Чтение по ключу может переместить запись"
                                + " в конец карты и прервать обход с ConcurrentModificationException."
                                + " Используйте значение текущей записи. Если порядок обращений важен,"
                                + " сначала сохраните отдельную копию ключей.").withConfidence(Confidence.PROBABLE))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }
}

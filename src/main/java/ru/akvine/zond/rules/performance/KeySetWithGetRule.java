package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CollectionKinds;

import java.util.List;

@Component
public class KeySetWithGetRule extends RepeatedSearchRule {
    @Override
    public String code() {
        return RuleCodes.KEY_SET_WITH_GET_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторный поиск значения при обходе ключей и записей той же карты";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sources) {
        return MapIterationScan.analyze(sources, targetJava()).stream()
                .filter(visit -> visit.readsValue() && !visit.invalidation())
                .map(this::report)
                .toList();
    }

    public Violation report(MapIterationScan.Visit visit) {
        SourceFile file = visit.source();
        Node site = visit.site();
        IteratedMap map = visit.map();
        if (visit.search() != null) {
            return violation(file, site, visit.search().advice());
        }
        String advice = map.view().getNameAsString().equals("forEach")
                ? "Используйте второй аргумент обработчика forEach."
                : "Если достаточно значения текущей записи, используйте entrySet() и getValue() или values().";
        boolean concurrent = CollectionKinds.isConcurrentMap(map.owner());
        String caveat = concurrent ? " В конкурентной карте новое чтение может намеренно получать более свежее значение."
                : " Сохраните порядок обхода и момент чтения при изменениях карты.";
        Violation risk = violation(file, site, "Код заново ищет значение по ключу при обходе той же карты."
                + " " + advice + caveat);
        return concurrent ? risk.withConfidence(Confidence.SUSPICION) : risk;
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

package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.concurrent.ConcurrentValueUpdates;

import java.util.List;

@Component
public class ConcurrentMapMutableValueRule extends EnterpriseRule {
    public ConcurrentMapMutableValueRule() {
        super(RuleCodes.CONCURRENT_MAP_MUTABLE_VALUE_RULE_CODE,
                "Изменяемое значение конкурентной карты используется без синхронизации",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        for (SourceFile source : scan.context().sources()) {
            for (ConcurrentValueUpdates.Update update : new ConcurrentValueUpdates(source).unsafe()) {
                List<Violation.Step> steps = scan.explainPaths() ? List.of(
                        scan.step(update.factory().create(), "Создание изменяемого значения в карте", 0),
                        scan.step(update.use(), "Изменение объекта после возврата из computeIfAbsent", 0))
                        : List.of();
                scan.report(update.use(), "Операция " + update.use().getNameAsString()
                        + " выполняется после выхода из computeIfAbsent. Параллельные обращения к одному ключу"
                        + " могут изменить один объект. Защитите само значение или заменяйте его атомарно", steps);
            }
        }
    }
}

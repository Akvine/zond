package ru.akvine.zond.rules.concurrency;

import java.util.List;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cache.VersionedCacheWrite;

@Component
public class NonAtomicCacheVersionRule extends EnterpriseRule {
    public NonAtomicCacheVersionRule() {
        super(RuleCodes.NON_ATOMIC_CACHE_VERSION_RULE_CODE,
                "Сравнение версии и запись в кеш выполняются раздельно",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        for (VersionedCacheWrite update : VersionedCacheWrite.of(scan)) {
            if (update.atomic()) {
                continue;
            }
            List<Violation.Step> steps = scan.explainPaths() ? List.of(
                    scan.step(update.read().site(), "Чтение текущей версии", 0),
                    scan.step(update.guard().getCondition(), "Проверка версии вне атомарного обновления", 0),
                    scan.step(update.write().site(), "Запись по тому же ключу", 0)) : List.of();
            scan.report(update.write().site(), "Между проверкой версии и записью возможна публикация более нового"
                    + " результата. Объедините сравнение и запись на стороне хранилища", steps);
        }
    }
}

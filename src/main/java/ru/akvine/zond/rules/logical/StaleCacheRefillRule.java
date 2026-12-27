package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CacheFacts;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cache.CacheDataFlows;

@Component
public class StaleCacheRefillRule extends EnterpriseRule {
    public StaleCacheRefillRule() {
        super(RuleCodes.STALE_CACHE_REFILL_RULE_CODE,
                "Запоздавшая загрузка может вернуть в кеш старые данные",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        for (CacheDataFlows.Change change : CacheDataFlows.changes(scan)) {
            if (change.update() != CacheDataFlows.Update.PRESENT || !change.read().usesLoadedKey()) {
                continue;
            }
            CacheFacts.Entry read = change.read().entry();
            if (read.operation().sync() || !read.operation().unless().isEmpty()
                    && !read.operation().unless().equalsIgnoreCase("false")
                    && !read.operation().unless().replace(" ", "").equals("#result==null")) {
                continue;
            }
            scan.report(read.annotation(), "Метод " + read.method().getNameAsString()
                    + " может прочитать прежнее значение, затем " + change.method().getNameAsString()
                    + " изменит запись и кеш " + read.region().name()
                    + ". Проверьте, может ли первый вызов записать старый ответ последним", change.path(scan));
        }
    }
}

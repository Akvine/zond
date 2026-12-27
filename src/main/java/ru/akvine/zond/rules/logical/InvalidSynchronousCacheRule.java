package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.AnnotationExpr;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cache.CacheOperations;

@Component
public class InvalidSynchronousCacheRule extends EnterpriseRule {
    public InvalidSynchronousCacheRule() {
        super(RuleCodes.INVALID_SYNCHRONOUS_CACHE_RULE_CODE,
                "Параметры синхронного кеширования несовместимы",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CacheOperations model = CacheOperations.of(scan);
        Set<AnnotationExpr> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (CacheOperations.Operation op : model.all()) {
            if (!op.sync() || !op.kind().equals(CacheOperations.READ) || !seen.add(op.annotation())) {
                continue;
            }
            if (model.of(op.method()).size() > 1) {
                scan.report(op.annotation(), "Для sync=true оставьте одну операцию @Cacheable на метод");
            } else if (!op.unless().isEmpty() && !op.unless().equals("?")) {
                scan.report(op.annotation(), "Spring не поддерживает unless вместе с sync=true, даже для константы");
            } else if (op.resolved() && op.names().size() > 1) {
                scan.report(op.annotation(), "При sync=true метод должен использовать один кеш");
            }
        }
    }
}

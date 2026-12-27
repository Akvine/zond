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
import ru.akvine.zond.rules.support.CacheAnnotations;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cache.CacheOperations;

@Component
public class ConflictingCacheOptionsRule extends EnterpriseRule {
    public ConflictingCacheOptionsRule() {
        super(RuleCodes.CONFLICTING_CACHE_OPTIONS_RULE_CODE,
                "Операция Spring Cache содержит взаимоисключающие параметры",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        Set<AnnotationExpr> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (CacheOperations.Operation operation : CacheOperations.of(scan).all()) {
            AnnotationExpr annotation = operation.annotation();
            if (!seen.add(annotation)) {
                continue;
            }
            if (explicit(scan, annotation, "key") && explicit(scan, annotation, "keyGenerator")) {
                scan.report(annotation, "Задайте либо key, либо keyGenerator");
            }
            if (explicit(scan, annotation, "cacheManager") && explicit(scan, annotation, "cacheResolver")) {
                scan.report(annotation, "Задайте либо cacheManager, либо cacheResolver");
            }
        }
    }

    private boolean explicit(Review scan, AnnotationExpr annotation, String name) {
        return CacheAnnotations.option(annotation, name, scan.classes()).isPresent();
    }
}

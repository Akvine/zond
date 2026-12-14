package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.PersistenceFacts;
import ru.akvine.zond.rules.support.Review;

import java.util.Set;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class EntityGraphCartesianProductRule extends EnterpriseRule {
    public EntityGraphCartesianProductRule() {
        super(RuleCodes.ENTITY_GRAPH_CARTESIAN_PRODUCT_RULE_CODE,
                "EntityGraph загружает несколько независимых коллекций с риском перемножения строк",
                ErrorLevel.MAJOR, ErrorType.PERFORMANCE, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods()
                .filter(m -> Annotations.has(m, "EntityGraph"))
                .forEach(
                        m -> {
                            Set<String> fields = PersistenceFacts.fetched(scan, m, false);
                            if (fields.size() > 1) {
                                scan.report(m, "Связи " + fields + " стоит загрузить раздельно");
                            }
                        });
    }
}

package ru.akvine.zond.rules.logical;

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
public class MultipleBagFetchRule extends EnterpriseRule {
    public MultipleBagFetchRule() {
        super(RuleCodes.MULTIPLE_BAG_FETCH_RULE_CODE,
                "Запрос одновременно загружает несколько коллекций без индекса с риском MultipleBagFetchException",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods()
                .filter(m -> Annotations.has(m, "Query"))
                .forEach(
                        m -> {
                            Set<String> fields = PersistenceFacts.fetched(scan, m, true);
                            if (fields.size() > 1) {
                                scan.report(m, "Связи " + fields + " стоит загрузить раздельно");
                            }
                        });
    }
}

package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.memory.GrowingCollections;

@Component
public class GrowingSharedCollectionRule extends EnterpriseRule {
    public GrowingSharedCollectionRule() {
        super(RuleCodes.GROWING_SHARED_COLLECTION_RULE_CODE,
                "В общей коллекции накапливаются элементы без видимой очистки или ограничения размера",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        GrowingCollections.inspect(scan);
    }
}

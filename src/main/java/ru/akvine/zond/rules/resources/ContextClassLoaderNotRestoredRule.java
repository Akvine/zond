package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.memory.ThreadLoaders;

@Component
public class ContextClassLoaderNotRestoredRule extends EnterpriseRule {
    public ContextClassLoaderNotRestoredRule() {
        super(RuleCodes.CONTEXT_CLASS_LOADER_NOT_RESTORED_RULE_CODE,
                "Загрузчик классов текущего потока изменяется без гарантированного восстановления",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ThreadLoaders.inspect(scan);
    }
}

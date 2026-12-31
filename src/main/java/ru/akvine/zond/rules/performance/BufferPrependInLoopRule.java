package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.rules.RuleCodes;

@Component
public class BufferPrependInLoopRule extends BufferShiftRule {
    @Override
    public String code() {
        return RuleCodes.BUFFER_PREPEND_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет повторные сдвиги текста при вставках и заменах в StringBuilder и StringBuffer";
    }

    @Override
    public boolean insertion() {
        return true;
    }
}
